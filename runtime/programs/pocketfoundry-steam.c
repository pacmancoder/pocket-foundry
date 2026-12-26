// Hooks Factorio's SteamContextInterface::unlockAchievement (and setStat when present) at runtime via LD_PRELOAD,
// forwarding framed binary events to Pocket Foundry's JavaSteam bridge over a non-blocking Unix domain socket.
//
// Standalone Linux Factorio binaries keep their symbol table (.symtab) and instantiate the stub base class
// SteamContextInterface in .data.rel.ro (GNU_RELRO) with no Steamworks SDK compiled in. All unlock paths call
// vtable->unlockAchievement(this, prototype->name.c_str()) virtually, including when mods are active. Factorio's
// sole modded-vs-vanilla distinction for achievements happens in PlayerData::PlayerData(), which calls stat() on
// either "achievements.dat" or "achievements-modded.dat" at startup; we observe the stat family to tag each event.
#define _GNU_SOURCE
#include "pocketfoundry-steam-protocol.h"

#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <link.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <unistd.h>

#define VTABLE_SYM "_ZTV21SteamContextInterface"
#define UNLOCK_SYM "_ZN21SteamContextInterface17unlockAchievementEPKc"
#define SET_STAT_SYM "_ZN21SteamContextInterface7setStatEPKci"

#define VANILLA_ACH_FILE "achievements.dat"
#define MODDED_ACH_FILE "achievements-modded.dat"
#define VANILLA_ACH_LEN 16u
#define MODDED_ACH_LEN 23u

static char sock_path[sizeof(((struct sockaddr_un*)0)->sun_path)];
static volatile int enabled;
static volatile int achievements_mode;

struct statx;
int statx(int dirfd, const char* path, int flags, unsigned int mask, struct statx* buf);

typedef int (*stat_fn_t)(const char*, struct stat*);
typedef int (*stat64_fn_t)(const char*, struct stat64*);
typedef int (*xstat_fn_t)(int, const char*, struct stat*);
typedef int (*xstat64_fn_t)(int, const char*, struct stat64*);
typedef int (*fstatat_fn_t)(int, const char*, struct stat*, int);
typedef int (*fstatat64_fn_t)(int, const char*, struct stat64*, int);
typedef int (*fxstatat_fn_t)(int, int, const char*, struct stat*, int);
typedef int (*fxstatat64_fn_t)(int, int, const char*, struct stat64*, int);
typedef int (*statx_fn_t)(int, const char*, int, unsigned int, struct statx*);
typedef void (*unlock_fn_t)(void*, const char*);
typedef void (*set_stat_fn_t)(void*, const char*, int);

static void* real_stat;
static void* real_stat64;
static void* real_lstat;
static void* real_lstat64;
static void* real_xstat;
static void* real_xstat64;
static void* real_lxstat;
static void* real_lxstat64;
static void* real_fstatat;
static void* real_fstatat64;
static void* real_fxstatat;
static void* real_fxstatat64;
static void* real_statx;

static void* orig_unlock;
static void* orig_set_stat;

static int has_suffix_with_len(const char* path, size_t len, const char* file, size_t flen) {
    return len >= flen && memcmp(path + len - flen, file, flen) == 0 && (len == flen || path[len - flen - 1] == '/');
}

static void observe_stat_path(const char* path) {
    if (!path) return;
    const size_t len = strlen(path);
    if (len < VANILLA_ACH_LEN || path[len - 1] != 't') return;
    if (has_suffix_with_len(path, len, MODDED_ACH_FILE, MODDED_ACH_LEN)) {
        // Modded is sticky within a process: Factorio only switches mod state via execve restart.
        __atomic_store_n(&achievements_mode, PF_STEAM_MODE_MODDED, __ATOMIC_RELEASE);
    } else if (has_suffix_with_len(path, len, VANILLA_ACH_FILE, VANILLA_ACH_LEN)) {
        int expected = PF_STEAM_MODE_UNKNOWN;
        __atomic_compare_exchange_n(
            &achievements_mode,
            &expected,
            PF_STEAM_MODE_VANILLA,
            0,
            __ATOMIC_RELEASE,
            __ATOMIC_RELAXED
        );
    }
}

static int fallback_fstatat(int dirfd, const char* path, void* buf, int flags) {
    return (int)syscall(SYS_newfstatat, dirfd, path, buf, flags);
}

static int xstat_ver_ok(int ver) {
#ifdef _STAT_VER
    if (ver != _STAT_VER) {
        errno = EINVAL;
        return 0;
    }
#else
    (void)ver;
#endif
    return 1;
}

int stat(const char* path, struct stat* buf) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_stat, __ATOMIC_ACQUIRE);
    if (raw) {
        stat_fn_t fn = (stat_fn_t)raw;
        const int rc = fn(path, buf);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    return fallback_fstatat(AT_FDCWD, path, buf, 0);
}

int stat64(const char* path, struct stat64* buf) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_stat64, __ATOMIC_ACQUIRE);
    if (raw) {
        stat64_fn_t fn = (stat64_fn_t)raw;
        const int rc = fn(path, buf);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    return fallback_fstatat(AT_FDCWD, path, buf, 0);
}

int lstat(const char* path, struct stat* buf) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_lstat, __ATOMIC_ACQUIRE);
    if (raw) {
        stat_fn_t fn = (stat_fn_t)raw;
        const int rc = fn(path, buf);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    return fallback_fstatat(AT_FDCWD, path, buf, AT_SYMLINK_NOFOLLOW);
}

int lstat64(const char* path, struct stat64* buf) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_lstat64, __ATOMIC_ACQUIRE);
    if (raw) {
        stat64_fn_t fn = (stat64_fn_t)raw;
        const int rc = fn(path, buf);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    return fallback_fstatat(AT_FDCWD, path, buf, AT_SYMLINK_NOFOLLOW);
}

int __xstat(int ver, const char* path, struct stat* buf);
int __xstat(int ver, const char* path, struct stat* buf) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_xstat, __ATOMIC_ACQUIRE);
    if (raw) {
        xstat_fn_t fn = (xstat_fn_t)raw;
        const int rc = fn(ver, path, buf);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    if (!xstat_ver_ok(ver)) return -1;
    return fallback_fstatat(AT_FDCWD, path, buf, 0);
}

int __xstat64(int ver, const char* path, struct stat64* buf);
int __xstat64(int ver, const char* path, struct stat64* buf) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_xstat64, __ATOMIC_ACQUIRE);
    if (raw) {
        xstat64_fn_t fn = (xstat64_fn_t)raw;
        const int rc = fn(ver, path, buf);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    if (!xstat_ver_ok(ver)) return -1;
    return fallback_fstatat(AT_FDCWD, path, buf, 0);
}

int __lxstat(int ver, const char* path, struct stat* buf);
int __lxstat(int ver, const char* path, struct stat* buf) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_lxstat, __ATOMIC_ACQUIRE);
    if (raw) {
        xstat_fn_t fn = (xstat_fn_t)raw;
        const int rc = fn(ver, path, buf);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    if (!xstat_ver_ok(ver)) return -1;
    return fallback_fstatat(AT_FDCWD, path, buf, AT_SYMLINK_NOFOLLOW);
}

int __lxstat64(int ver, const char* path, struct stat64* buf);
int __lxstat64(int ver, const char* path, struct stat64* buf) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_lxstat64, __ATOMIC_ACQUIRE);
    if (raw) {
        xstat64_fn_t fn = (xstat64_fn_t)raw;
        const int rc = fn(ver, path, buf);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    if (!xstat_ver_ok(ver)) return -1;
    return fallback_fstatat(AT_FDCWD, path, buf, AT_SYMLINK_NOFOLLOW);
}

int fstatat(int dirfd, const char* path, struct stat* buf, int flags) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_fstatat, __ATOMIC_ACQUIRE);
    if (raw) {
        fstatat_fn_t fn = (fstatat_fn_t)raw;
        const int rc = fn(dirfd, path, buf, flags);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    return fallback_fstatat(dirfd, path, buf, flags);
}

int fstatat64(int dirfd, const char* path, struct stat64* buf, int flags) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_fstatat64, __ATOMIC_ACQUIRE);
    if (raw) {
        fstatat64_fn_t fn = (fstatat64_fn_t)raw;
        const int rc = fn(dirfd, path, buf, flags);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    return fallback_fstatat(dirfd, path, buf, flags);
}

int __fxstatat(int ver, int dirfd, const char* path, struct stat* buf, int flags);
int __fxstatat(int ver, int dirfd, const char* path, struct stat* buf, int flags) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_fxstatat, __ATOMIC_ACQUIRE);
    if (raw) {
        fxstatat_fn_t fn = (fxstatat_fn_t)raw;
        const int rc = fn(ver, dirfd, path, buf, flags);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    if (!xstat_ver_ok(ver)) return -1;
    return fallback_fstatat(dirfd, path, buf, flags);
}

int __fxstatat64(int ver, int dirfd, const char* path, struct stat64* buf, int flags);
int __fxstatat64(int ver, int dirfd, const char* path, struct stat64* buf, int flags) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_fxstatat64, __ATOMIC_ACQUIRE);
    if (raw) {
        fxstatat64_fn_t fn = (fxstatat64_fn_t)raw;
        const int rc = fn(ver, dirfd, path, buf, flags);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
    if (!xstat_ver_ok(ver)) return -1;
    return fallback_fstatat(dirfd, path, buf, flags);
}

int statx(int dirfd, const char* path, int flags, unsigned int mask, struct statx* buf) {
    observe_stat_path(path);
    void* raw = __atomic_load_n(&real_statx, __ATOMIC_ACQUIRE);
    if (raw) {
        statx_fn_t fn = (statx_fn_t)raw;
        const int rc = fn(dirfd, path, flags, mask, buf);
        __asm__ volatile("" ::: "memory");
        return rc;
    }
#ifdef SYS_statx
    return (int)syscall(SYS_statx, dirfd, path, flags, mask, buf);
#else
    (void)dirfd;
    (void)path;
    (void)flags;
    (void)mask;
    (void)buf;
    errno = ENOSYS;
    return -1;
#endif
}

static int valid_id(const char* name, size_t* out_len) {
    if (!name || !name[0]) return 0;
    size_t len = 0;
    while (name[len]) {
        const unsigned char c = (unsigned char)name[len];
        const int ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') ||
                       c == '_' || c == '.' || c == '-';
        if (len >= PF_STEAM_MAX_ID_LEN || !ok) return 0;
        len++;
    }
    if (out_len) *out_len = len;
    return 1;
}

static void send_event(const uint8_t* frame, size_t len) {
    const size_t plen = strlen(sock_path);
    if (plen == 0 || plen >= sizeof(((struct sockaddr_un*)0)->sun_path)) return;

    const int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return;

    union {
        struct sockaddr sa;
        struct sockaddr_un un;
    } addr;
    memset(&addr, 0, sizeof addr);
    addr.un.sun_family = AF_UNIX;
    memcpy(addr.un.sun_path, sock_path, plen + 1);
    const socklen_t addrlen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + plen + 1);

    int rc;
    do {
        rc = connect(fd, &addr.sa, addrlen);
    } while (rc < 0 && errno == EINTR);

    if (rc == 0) {
        size_t sent = 0;
        while (sent < len) {
            const ssize_t n = send(fd, frame + sent, len - sent, MSG_NOSIGNAL | MSG_DONTWAIT);
            if (n < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (n == 0) break;
            sent += (size_t)n;
        }
    }
    close(fd);
}

static uint8_t current_mode(void) {
    const int mode = __atomic_load_n(&achievements_mode, __ATOMIC_ACQUIRE);
    if (mode == PF_STEAM_MODE_VANILLA || mode == PF_STEAM_MODE_MODDED) return (uint8_t)mode;
    return (uint8_t)PF_STEAM_MODE_UNKNOWN;
}

static void hook_unlock_achievement(void* self, const char* name) {
    const int saved_errno = errno;
    size_t id_len = 0;
    if (__atomic_load_n(&enabled, __ATOMIC_ACQUIRE) && valid_id(name, &id_len)) {
        uint8_t frame[PF_STEAM_MAX_FRAME_SIZE];
        const size_t frame_len = pf_steam_encode_unlock(frame, sizeof frame, current_mode(), name, id_len);
        if (frame_len > 0) send_event(frame, frame_len);
    }
    errno = saved_errno;
    void* raw = __atomic_load_n(&orig_unlock, __ATOMIC_ACQUIRE);
    if (raw) {
        unlock_fn_t fn = (unlock_fn_t)raw;
        fn(self, name);
        // Prevent tail-call optimization into a BTI-unsafe indirect br on aarch64.
        __asm__ volatile("" ::: "memory");
    }
}

static void hook_set_stat(void* self, const char* name, int value) {
    const int saved_errno = errno;
    size_t id_len = 0;
    if (__atomic_load_n(&enabled, __ATOMIC_ACQUIRE) && valid_id(name, &id_len)) {
        uint8_t frame[PF_STEAM_MAX_FRAME_SIZE];
        const size_t frame_len = pf_steam_encode_stat(frame, sizeof frame, current_mode(), name, id_len, (int32_t)value);
        if (frame_len > 0) send_event(frame, frame_len);
    }
    errno = saved_errno;
    void* raw = __atomic_load_n(&orig_set_stat, __ATOMIC_ACQUIRE);
    if (raw) {
        set_stat_fn_t fn = (set_stat_fn_t)raw;
        fn(self, name, value);
        // Prevent tail-call optimization into a BTI-unsafe indirect br on aarch64.
        __asm__ volatile("" ::: "memory");
    }
}

struct main_obj {
    uintptr_t base;
    uintptr_t first_load_va;
    uintptr_t first_load_off;
    int has_load;
    int found;
};

static int first_object(struct dl_phdr_info* info, size_t size, void* out) {
    (void)size;
    struct main_obj* obj = (struct main_obj*)out;
    obj->base = info->dlpi_addr;
    obj->first_load_va = 0;
    obj->first_load_off = 0;
    obj->has_load = 0;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; i++) {
        if (info->dlpi_phdr[i].p_type == PT_LOAD) {
            obj->first_load_va = info->dlpi_phdr[i].p_vaddr;
            obj->first_load_off = info->dlpi_phdr[i].p_offset;
            obj->has_load = 1;
            break;
        }
    }
    obj->found = 1;
    return 1;
}

struct map_entry {
    uintptr_t lo;
    uintptr_t hi;
    uintptr_t offset;
    int readable;
    int writable;
    int executable;
    const char* path;
};

static int parse_hex(const char** pp, uintptr_t* out) {
    const char* p = *pp;
    uintptr_t val = 0;
    int digits = 0;
    while (*p) {
        const unsigned char c = (unsigned char)*p;
        unsigned int d;
        if (c >= '0' && c <= '9') d = (unsigned int)(c - '0');
        else if (c >= 'a' && c <= 'f') d = (unsigned int)(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') d = (unsigned int)(c - 'A' + 10);
        else break;
        if (val > (UINTPTR_MAX >> 4)) return 0;
        val = (val << 4) | d;
        digits++;
        p++;
    }
    if (digits == 0) return 0;
    *pp = p;
    *out = val;
    return 1;
}

static void skip_spaces(const char** pp) {
    const char* p = *pp;
    while (*p == ' ' || *p == '\t') p++;
    *pp = p;
}

static void skip_token(const char** pp) {
    const char* p = *pp;
    while (*p && *p != ' ' && *p != '\t') p++;
    *pp = p;
}

static int parse_maps_line(char* line, struct map_entry* entry) {
    const char* p = line;
    if (!parse_hex(&p, &entry->lo)) return 0;
    if (*p != '-') return 0;
    p++;
    if (!parse_hex(&p, &entry->hi) || entry->hi < entry->lo) return 0;
    skip_spaces(&p);
    if (!p[0] || !p[1] || !p[2] || !p[3]) return 0;
    entry->readable = p[0] == 'r';
    entry->writable = p[1] == 'w';
    entry->executable = p[2] == 'x';
    skip_token(&p);
    skip_spaces(&p);
    if (!parse_hex(&p, &entry->offset)) return 0;
    skip_spaces(&p);
    skip_token(&p); // dev
    skip_spaces(&p);
    skip_token(&p); // inode
    skip_spaces(&p);
    char* path = (char*)p;
    size_t len = strlen(path);
    while (len > 0 && (path[len - 1] == '\r' || path[len - 1] == ' ' || path[len - 1] == '\t')) {
        path[--len] = '\0';
    }
    entry->path = len > 0 ? path : NULL;
    return 1;
}

// Raw open/read scanner avoids malloc so constructor order with libpocketfoundry-cold.so cannot matter.
static int scan_proc_maps(int (*cb)(const struct map_entry*, void*), void* ctx) {
    const int fd = open("/proc/self/maps", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;

    char buf[4096];
    char line[PATH_MAX + 256];
    size_t line_len = 0;
    int overflow = 0;
    int stopped = 0;

    for (;;) {
        const ssize_t n = read(fd, buf, sizeof buf);
        if (n < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (n == 0) break;
        for (ssize_t i = 0; i < n; i++) {
            const char ch = buf[i];
            if (ch == '\n') {
                if (!overflow && line_len > 0) {
                    line[line_len] = '\0';
                    struct map_entry entry;
                    if (parse_maps_line(line, &entry) && cb(&entry, ctx)) {
                        stopped = 1;
                        goto done;
                    }
                }
                line_len = 0;
                overflow = 0;
            } else if (!overflow) {
                if (line_len + 1 < sizeof line) line[line_len++] = ch;
                else overflow = 1;
            }
        }
    }
    if (!stopped && !overflow && line_len > 0) {
        line[line_len] = '\0';
        struct map_entry entry;
        if (parse_maps_line(line, &entry) && cb(&entry, ctx)) stopped = 1;
    }

done:
    close(fd);
    return stopped;
}

struct path_query {
    uintptr_t target_lo;
    uintptr_t target_off;
    char* out;
    size_t room;
};

static int match_program_path(const struct map_entry* entry, void* ctx) {
    struct path_query* q = (struct path_query*)ctx;
    if (entry->lo != q->target_lo || entry->offset != q->target_off || !entry->path) return 0;
    if (entry->path[0] != '/') return 0;
    const size_t len = strlen(entry->path);
    if (len == 0 || len >= q->room) return 0;
    memcpy(q->out, entry->path, len + 1);
    return 1;
}

// The game is started through the dynamic loader, so /proc/self/exe is the loader.
static int find_program_path(uintptr_t target_lo, uintptr_t target_off, char* out, size_t room) {
    struct path_query q = {target_lo, target_off, out, room};
    return scan_proc_maps(match_program_path, &q);
}

struct vma_query {
    uintptr_t lo;
    uintptr_t hi;
    int readable;
    int writable;
    int executable;
};

static int match_vma(const struct map_entry* entry, void* ctx) {
    struct vma_query* q = (struct vma_query*)ctx;
    if (q->lo >= entry->lo && q->hi <= entry->hi) {
        q->readable = entry->readable;
        q->writable = entry->writable;
        q->executable = entry->executable;
        return 1;
    }
    return 0;
}

static int find_vma_perms(uintptr_t addr, size_t size, int* readable, int* writable, int* executable) {
    uintptr_t end = 0;
    if (__builtin_add_overflow(addr, size, &end)) return 0;
    struct vma_query q = {addr, end, 0, 0, 0};
    if (!scan_proc_maps(match_vma, &q)) return 0;
    *readable = q.readable;
    *writable = q.writable;
    *executable = q.executable;
    return 1;
}

static int range_ok(size_t total, size_t offset, size_t size) {
    size_t end = 0;
    return !__builtin_add_overflow(offset, size, &end) && end <= total;
}

struct found_syms {
    uintptr_t vtable_va;
    size_t vtable_size;
    uintptr_t unlock_va;
    uintptr_t set_stat_va;
    int has_vtable;
    int has_unlock;
    int has_set_stat;
};

static int find_symbols(const char* path, struct found_syms* out_syms) {
    memset(out_syms, 0, sizeof *out_syms);
    const int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || st.st_size < (off_t)sizeof(Elf64_Ehdr)) {
        close(fd);
        return 0;
    }
    const size_t file_size = (size_t)st.st_size;
    const uint8_t* file = (const uint8_t*)mmap(NULL, file_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (file == MAP_FAILED) return 0;

    const Elf64_Ehdr* eh = (const Elf64_Ehdr*)file;
    if (memcmp(eh->e_ident, ELFMAG, SELFMAG) != 0 ||
        eh->e_ident[EI_CLASS] != ELFCLASS64 ||
        eh->e_ident[EI_DATA] != ELFDATA2LSB ||
        eh->e_shentsize != sizeof(Elf64_Shdr) ||
        eh->e_shoff == 0 ||
        ((size_t)eh->e_shoff % _Alignof(Elf64_Shdr)) != 0) {
        goto out;
    }
    size_t shnum = eh->e_shnum;
    if (shnum == 0 && range_ok(file_size, (size_t)eh->e_shoff, sizeof(Elf64_Shdr))) {
        shnum = (size_t)((const Elf64_Shdr*)(file + eh->e_shoff))->sh_size;
    }
    size_t sh_table_size = 0;
    if (shnum == 0 ||
        __builtin_mul_overflow(shnum, sizeof(Elf64_Shdr), &sh_table_size) ||
        !range_ok(file_size, (size_t)eh->e_shoff, sh_table_size)) {
        goto out;
    }

    const Elf64_Shdr* sh = (const Elf64_Shdr*)(file + eh->e_shoff);
    for (size_t s = 0; s < shnum; s++) {
        if (sh[s].sh_type != SHT_SYMTAB) continue;
        if (sh[s].sh_link >= shnum || sh[s].sh_entsize != sizeof(Elf64_Sym)) continue;
        if (((size_t)sh[s].sh_offset % _Alignof(Elf64_Sym)) != 0) continue;
        const Elf64_Shdr* str_sh = &sh[sh[s].sh_link];
        if (str_sh->sh_type != SHT_STRTAB) continue;
        if (!range_ok(file_size, (size_t)sh[s].sh_offset, (size_t)sh[s].sh_size) ||
            !range_ok(file_size, (size_t)str_sh->sh_offset, (size_t)str_sh->sh_size)) {
            continue;
        }
        const Elf64_Sym* syms = (const Elf64_Sym*)(file + sh[s].sh_offset);
        const char* names = (const char*)(file + str_sh->sh_offset);
        const size_t str_size = (size_t)str_sh->sh_size;
        const size_t count = (size_t)sh[s].sh_size / sizeof(Elf64_Sym);
        for (size_t i = 0; i < count && !(out_syms->has_vtable && out_syms->has_unlock && out_syms->has_set_stat); i++) {
            if (syms[i].st_shndx == SHN_UNDEF || syms[i].st_shndx >= SHN_LORESERVE || syms[i].st_value == 0) {
                continue;
            }
            const size_t name_off = syms[i].st_name;
            if (name_off >= str_size) continue;
            const char* name = names + name_off;
            if (!memchr(name, '\0', str_size - name_off)) continue;
            if (!out_syms->has_vtable && ELF64_ST_TYPE(syms[i].st_info) == STT_OBJECT &&
                syms[i].st_size >= 3 * sizeof(uintptr_t) && strcmp(name, VTABLE_SYM) == 0) {
                out_syms->vtable_va = (uintptr_t)syms[i].st_value;
                out_syms->vtable_size = (size_t)syms[i].st_size;
                out_syms->has_vtable = 1;
            } else if (!out_syms->has_unlock && ELF64_ST_TYPE(syms[i].st_info) == STT_FUNC &&
                       strcmp(name, UNLOCK_SYM) == 0) {
                out_syms->unlock_va = (uintptr_t)syms[i].st_value;
                out_syms->has_unlock = 1;
            } else if (!out_syms->has_set_stat && ELF64_ST_TYPE(syms[i].st_info) == STT_FUNC &&
                       strcmp(name, SET_STAT_SYM) == 0) {
                out_syms->set_stat_va = (uintptr_t)syms[i].st_value;
                out_syms->has_set_stat = 1;
            }
        }
    }

out:
    munmap((void*)file, file_size);
    return out_syms->has_vtable && out_syms->has_unlock;
}

static int patch_vtable_slot(
    uintptr_t* slots,
    size_t nslots,
    uintptr_t target,
    uintptr_t replacement,
    void** orig_out,
    uintptr_t page,
    size_t* out_slot
) {
    // Skip Itanium ABI offset-to-top (slot 0) and typeinfo pointer (slot 1).
    size_t hit = nslots;
    for (size_t i = 2; i < nslots; i++) {
        if (slots[i] == target) {
            hit = i;
            break;
        }
    }
    if (hit == nslots) return 0;

    const uintptr_t slot_addr = (uintptr_t)&slots[hit];
    int r = 0, w = 0, x = 0;
    if (!find_vma_perms(slot_addr, sizeof(uintptr_t), &r, &w, &x) || !r || x) {
        fprintf(stderr, "Steam achievements: unexpected vtable slot permissions\n");
        return 0;
    }

    const uintptr_t page_lo = slot_addr & ~(page - 1);
    const uintptr_t page_hi = (slot_addr + sizeof(uintptr_t) + page - 1) & ~(page - 1);
    // Only toggle permissions if the kernel actually mapped the page read-only; this keeps partial-page RELRO
    // tail pages (e.g. 4 KB-aligned RELRO on a 16 KB page device sharing .data/.got.plt) writable.
    if (!w && mprotect((void*)page_lo, (size_t)(page_hi - page_lo), PROT_READ | PROT_WRITE) != 0) {
        fprintf(stderr, "Steam achievements: mprotect RW failed: %s\n", strerror(errno));
        return 0;
    }
    __atomic_store_n(orig_out, (void*)slots[hit], __ATOMIC_RELEASE);
    __atomic_store_n(&slots[hit], replacement, __ATOMIC_RELEASE);
    if (!w && mprotect((void*)page_lo, (size_t)(page_hi - page_lo), PROT_READ) != 0) {
        fprintf(stderr, "Steam achievements: mprotect RO failed: %s\n", strerror(errno));
    }
    if (out_slot) *out_slot = hit;
    return 1;
}

static int install_hook(void) {
    const long sc_page = sysconf(_SC_PAGESIZE);
    if (sc_page <= 0) return 0;
    const uintptr_t page = (uintptr_t)sc_page;

    struct main_obj obj = {0};
    dl_iterate_phdr(first_object, &obj);
    if (!obj.found || !obj.has_load) return 0;

    uintptr_t load_addr = 0;
    if (__builtin_add_overflow(obj.base, obj.first_load_va, &load_addr)) return 0;
    const uintptr_t load_lo = load_addr & ~(page - 1);
    const uintptr_t load_off = obj.first_load_off & ~(page - 1);

    char path[PATH_MAX];
    if (!find_program_path(load_lo, load_off, path, sizeof path)) return 0;

    struct found_syms syms;
    if (!find_symbols(path, &syms)) {
        fprintf(stderr, "Steam achievements: symbols not found in %s\n", path);
        return 0;
    }

    uintptr_t vtable_addr = 0, vtable_end = 0, unlock_target = 0;
    if (__builtin_add_overflow(obj.base, syms.vtable_va, &vtable_addr) ||
        __builtin_add_overflow(vtable_addr, syms.vtable_size, &vtable_end) ||
        __builtin_add_overflow(obj.base, syms.unlock_va, &unlock_target) ||
        (vtable_addr & (sizeof(uintptr_t) - 1)) != 0) {
        fprintf(stderr, "Steam achievements: invalid vtable bounds in %s\n", path);
        return 0;
    }
    (void)vtable_end;

    int vt_r = 0, vt_w = 0, vt_x = 0;
    if (!find_vma_perms(vtable_addr, syms.vtable_size, &vt_r, &vt_w, &vt_x) || !vt_r || vt_x) {
        fprintf(stderr, "Steam achievements: vtable VMA not readable non-exec\n");
        return 0;
    }

    uintptr_t* slots = (uintptr_t*)vtable_addr;
    const size_t nslots = syms.vtable_size / sizeof(uintptr_t);
    size_t unlock_slot = 0;
    if (!patch_vtable_slot(
            slots,
            nslots,
            unlock_target,
            (uintptr_t)&hook_unlock_achievement,
            &orig_unlock,
            page,
            &unlock_slot)) {
        fprintf(stderr, "Steam achievements: unlockAchievement slot not found in vtable\n");
        return 0;
    }
    fprintf(stderr, "Steam achievements: hooked SteamContextInterface::unlockAchievement (slot %zu)\n", unlock_slot);

    if (syms.has_set_stat) {
        uintptr_t set_stat_target = 0;
        size_t stat_slot = 0;
        if (!__builtin_add_overflow(obj.base, syms.set_stat_va, &set_stat_target) &&
            patch_vtable_slot(
                slots,
                nslots,
                set_stat_target,
                (uintptr_t)&hook_set_stat,
                &orig_set_stat,
                page,
                &stat_slot)) {
            fprintf(stderr, "Steam achievements: hooked SteamContextInterface::setStat (slot %zu)\n", stat_slot);
        }
    }
    return 1;
}

static void resolve_symbol(const char* name, void* self_fn, void** out) {
    void* next = dlsym(RTLD_NEXT, name);
    if (next && next != self_fn) {
        __atomic_store_n(out, next, __ATOMIC_RELEASE);
    }
}

__attribute__((constructor)) static void start(void) {
    resolve_symbol("stat", (void*)stat, &real_stat);
    resolve_symbol("stat64", (void*)stat64, &real_stat64);
    resolve_symbol("lstat", (void*)lstat, &real_lstat);
    resolve_symbol("lstat64", (void*)lstat64, &real_lstat64);
    resolve_symbol("__xstat", (void*)__xstat, &real_xstat);
    resolve_symbol("__xstat64", (void*)__xstat64, &real_xstat64);
    resolve_symbol("__lxstat", (void*)__lxstat, &real_lxstat);
    resolve_symbol("__lxstat64", (void*)__lxstat64, &real_lxstat64);
    resolve_symbol("fstatat", (void*)fstatat, &real_fstatat);
    resolve_symbol("fstatat64", (void*)fstatat64, &real_fstatat64);
    resolve_symbol("__fxstatat", (void*)__fxstatat, &real_fxstatat);
    resolve_symbol("__fxstatat64", (void*)__fxstatat64, &real_fxstatat64);
    resolve_symbol("statx", (void*)statx, &real_statx);

    const char* path = getenv(PF_STEAM_SOCKET_ENV);
    if (!path || !*path) return;
    const size_t len = strlen(path);
    if (len >= sizeof sock_path) {
        fprintf(stderr, "Steam achievements: socket path too long\n");
        return;
    }
    memcpy(sock_path, path, len + 1);
    if (install_hook()) {
        __atomic_store_n(&enabled, 1, __ATOMIC_RELEASE);
    }
}
