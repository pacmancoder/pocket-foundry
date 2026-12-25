// Hooks Factorio's SteamContextInterface::unlockAchievement stub at runtime via LD_PRELOAD, forwarding unlocked
// achievement IDs to Pocket Foundry's JavaSteam bridge over a Unix domain socket.
//
// Standalone Linux Factorio binaries keep their symbol table (.symtab) and instantiate the stub base class
// SteamContextInterface in .data.rel.ro (GNU_RELRO) with no Steamworks SDK compiled in. All unlock paths call
// vtable->unlockAchievement(this, prototype->name.c_str()) virtually, including when mods are active. Factorio's
// sole modded-vs-vanilla distinction for achievements happens in PlayerData::PlayerData(), which calls stat() on
// either "achievements.dat" or "achievements-modded.dat" at startup; we observe that call to tag each event.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <link.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

#define SOCKET_ENV "POCKETFOUNDRY_STEAM"
#define VTABLE_SYM "_ZTV21SteamContextInterface"
#define UNLOCK_SYM "_ZN21SteamContextInterface17unlockAchievementEPKc"
#define MAX_ID_LEN 128

enum {
    MODE_UNKNOWN = 0,
    MODE_VANILLA = 1,
    MODE_MODDED = 2,
};

static char sock_path[sizeof(((struct sockaddr_un*)0)->sun_path)];
static volatile int enabled;
static volatile int achievements_mode;
static int (*real_stat)(const char*, struct stat*);
static void (*orig_unlock)(void*, const char*);

static int has_file_suffix(const char* path, const char* file) {
    const size_t len = strlen(path);
    const size_t flen = strlen(file);
    return len >= flen && strcmp(path + len - flen, file) == 0 && (len == flen || path[len - flen - 1] == '/');
}

static void observe_stat_path(const char* path) {
    if (!path) return;
    if (has_file_suffix(path, "achievements.dat")) {
        __atomic_store_n(&achievements_mode, MODE_VANILLA, __ATOMIC_RELEASE);
    } else if (has_file_suffix(path, "achievements-modded.dat")) {
        __atomic_store_n(&achievements_mode, MODE_MODDED, __ATOMIC_RELEASE);
    }
}

int stat(const char* path, struct stat* buf) {
    observe_stat_path(path);
    int (*fn)(const char*, struct stat*) = __atomic_load_n(&real_stat, __ATOMIC_ACQUIRE);
    if (fn) return fn(path, buf);
    return fstatat(AT_FDCWD, path, buf, 0);
}

static int valid_id(const char* name, size_t* out_len) {
    if (!name || !name[0]) return 0;
    size_t len = 0;
    while (name[len]) {
        const unsigned char c = (unsigned char)name[len];
        if (len >= MAX_ID_LEN || c <= 0x20 || c >= 0x7f) return 0;
        len++;
    }
    if (out_len) *out_len = len;
    return 1;
}

static void send_event(const char* msg, size_t len) {
    const int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return;
    struct timeval tv = {.tv_sec = 0, .tv_usec = 100000};
    (void)setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof addr);
    addr.sun_family = AF_UNIX;
    const size_t plen = strlen(sock_path);
    if (plen == 0 || plen >= sizeof addr.sun_path) {
        close(fd);
        return;
    }
    memcpy(addr.sun_path, sock_path, plen + 1);
    if (connect(fd, (struct sockaddr*)&addr, sizeof addr) == 0) {
        size_t sent = 0;
        while (sent < len) {
            const ssize_t n = send(fd, msg + sent, len - sent, MSG_NOSIGNAL);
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

static void hook_unlock_achievement(void* self, const char* name) {
    size_t id_len = 0;
    if (__atomic_load_n(&enabled, __ATOMIC_ACQUIRE) && valid_id(name, &id_len)) {
        const int mode = __atomic_load_n(&achievements_mode, __ATOMIC_ACQUIRE);
        const char mode_ch = mode == MODE_VANILLA ? 'V' : mode == MODE_MODDED ? 'M' : 'U';
        char msg[MAX_ID_LEN + 8];
        const int n = snprintf(msg, sizeof msg, "U %c %s\n", mode_ch, name);
        if (n > 0 && (size_t)n < sizeof msg) send_event(msg, (size_t)n);
    }
    if (orig_unlock) orig_unlock(self, name);
}

struct main_obj {
    uintptr_t base;
    uintptr_t first_load_va;
    uintptr_t relro_lo;
    uintptr_t relro_hi;
    int has_relro;
    int found;
};

static int first_object(struct dl_phdr_info* info, size_t size, void* out) {
    (void)size;
    struct main_obj* obj = (struct main_obj*)out;
    obj->base = info->dlpi_addr;
    obj->first_load_va = 0;
    obj->has_relro = 0;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; i++) {
        if (info->dlpi_phdr[i].p_type == PT_LOAD && info->dlpi_phdr[i].p_offset == 0) {
            obj->first_load_va = info->dlpi_phdr[i].p_vaddr;
        } else if (info->dlpi_phdr[i].p_type == PT_GNU_RELRO) {
            obj->relro_lo = info->dlpi_addr + info->dlpi_phdr[i].p_vaddr;
            obj->relro_hi = obj->relro_lo + info->dlpi_phdr[i].p_memsz;
            obj->has_relro = 1;
        }
    }
    obj->found = 1;
    return 1;
}

// The game is started through the dynamic loader, so /proc/self/exe is the loader.
static int program_path(uintptr_t target_lo, char* out, size_t room) {
    FILE* f = fopen("/proc/self/maps", "r");
    if (!f) return 0;
    char line[1024];
    int found = 0;
    while (!found && fgets(line, sizeof line, f)) {
        unsigned long lo = 0, offset = 0;
        int pos = 0;
        if (sscanf(line, "%lx-%*x %*s %lx %*s %*s %n", &lo, &offset, &pos) == 2 &&
            pos > 0 && lo == target_lo && offset == 0) {
            char* p = line + pos;
            while (*p == ' ' || *p == '\t') p++;
            size_t len = strlen(p);
            while (len > 0 && (p[len - 1] == '\n' || p[len - 1] == '\r')) p[--len] = '\0';
            if (len > 0 && p[0] == '/' && len < room) {
                memcpy(out, p, len + 1);
                found = 1;
            }
        }
    }
    fclose(f);
    return found;
}

static int range_ok(size_t total, size_t offset, size_t size) {
    size_t end = 0;
    return !__builtin_add_overflow(offset, size, &end) && end <= total;
}

static int find_symbols(const char* path, uintptr_t* vtable_va, size_t* vtable_size, uintptr_t* unlock_va) {
    const int fd = open(path, O_RDONLY | O_CLOEXEC);
    struct stat st;
    if (fd < 0) return 0;
    if (fstat(fd, &st) != 0 || st.st_size < (off_t)sizeof(Elf64_Ehdr)) {
        close(fd);
        return 0;
    }
    const size_t file_size = (size_t)st.st_size;
    const uint8_t* file = (const uint8_t*)mmap(NULL, file_size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (file == MAP_FAILED) return 0;

    int found_vt = 0, found_fn = 0;
    const Elf64_Ehdr* eh = (const Elf64_Ehdr*)file;
    size_t sh_table_size = 0;
    if (memcmp(eh->e_ident, ELFMAG, SELFMAG) != 0 ||
        eh->e_ident[EI_CLASS] != ELFCLASS64 ||
        eh->e_ident[EI_DATA] != ELFDATA2LSB ||
        eh->e_shentsize != sizeof(Elf64_Shdr) ||
        eh->e_shnum == 0 ||
        __builtin_mul_overflow((size_t)eh->e_shnum, sizeof(Elf64_Shdr), &sh_table_size) ||
        !range_ok(file_size, (size_t)eh->e_shoff, sh_table_size)) {
        goto out;
    }

    const Elf64_Shdr* sh = (const Elf64_Shdr*)(file + eh->e_shoff);
    for (Elf64_Half s = 0; s < eh->e_shnum; s++) {
        if (sh[s].sh_type != SHT_SYMTAB) continue;
        if (sh[s].sh_link >= eh->e_shnum || sh[s].sh_entsize != sizeof(Elf64_Sym)) continue;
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
        for (size_t i = 0; i < count && !(found_vt && found_fn); i++) {
            const size_t name_off = syms[i].st_name;
            if (name_off >= str_size) continue;
            const char* name = names + name_off;
            if (!memchr(name, '\0', str_size - name_off)) continue;
            if (!found_vt && syms[i].st_size >= 3 * sizeof(uintptr_t) && strcmp(name, VTABLE_SYM) == 0) {
                *vtable_va = (uintptr_t)syms[i].st_value;
                *vtable_size = (size_t)syms[i].st_size;
                found_vt = 1;
            } else if (!found_fn && ELF64_ST_TYPE(syms[i].st_info) == STT_FUNC && strcmp(name, UNLOCK_SYM) == 0) {
                *unlock_va = (uintptr_t)syms[i].st_value;
                found_fn = 1;
            }
        }
    }

out:
    munmap((void*)file, file_size);
    return found_vt && found_fn;
}

static int install_hook(void) {
    struct main_obj obj = {0};
    dl_iterate_phdr(first_object, &obj);
    if (!obj.found) return 0;

    char path[1024];
    if (!program_path(obj.base + obj.first_load_va, path, sizeof path)) return 0;

    uintptr_t vtable_va = 0, unlock_va = 0;
    size_t vtable_size = 0;
    if (!find_symbols(path, &vtable_va, &vtable_size, &unlock_va)) {
        fprintf(stderr, "Steam achievements: symbols not found in %s\n", path);
        return 0;
    }

    uintptr_t* slots = (uintptr_t*)(obj.base + vtable_va);
    const uintptr_t target = obj.base + unlock_va;
    const size_t nslots = vtable_size / sizeof(uintptr_t);
    size_t hit = nslots;
    for (size_t i = 0; i < nslots; i++) {
        if (slots[i] == target) {
            hit = i;
            break;
        }
    }
    if (hit == nslots) {
        fprintf(stderr, "Steam achievements: unlockAchievement slot not found in vtable\n");
        return 0;
    }

    const uintptr_t slot_addr = (uintptr_t)&slots[hit];
    const int in_relro = obj.has_relro && slot_addr >= obj.relro_lo && slot_addr < obj.relro_hi;
    const long sc_page = sysconf(_SC_PAGESIZE);
    if (sc_page <= 0) return 0;
    const uintptr_t page = (uintptr_t)sc_page;
    const uintptr_t page_lo = slot_addr & ~(page - 1);
    const uintptr_t page_hi = (slot_addr + sizeof(uintptr_t) + page - 1) & ~(page - 1);
    if (in_relro && mprotect((void*)page_lo, (size_t)(page_hi - page_lo), PROT_READ | PROT_WRITE) != 0) {
        fprintf(stderr, "Steam achievements: mprotect RW failed: %s\n", strerror(errno));
        return 0;
    }
    orig_unlock = (void (*)(void*, const char*))slots[hit];
    __atomic_store_n(&slots[hit], (uintptr_t)&hook_unlock_achievement, __ATOMIC_RELEASE);
    if (in_relro && mprotect((void*)page_lo, (size_t)(page_hi - page_lo), PROT_READ) != 0) {
        fprintf(stderr, "Steam achievements: mprotect RO failed: %s\n", strerror(errno));
    }
    fprintf(stderr, "Steam achievements: hooked SteamContextInterface::unlockAchievement (slot %zu)\n", hit);
    return 1;
}

__attribute__((constructor)) static void start(void) {
    void* next_stat = dlsym(RTLD_NEXT, "stat");
    if (next_stat && next_stat != (void*)stat) {
        __atomic_store_n(&real_stat, (int (*)(const char*, struct stat*))next_stat, __ATOMIC_RELEASE);
    }
    const char* path = getenv(SOCKET_ENV);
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
