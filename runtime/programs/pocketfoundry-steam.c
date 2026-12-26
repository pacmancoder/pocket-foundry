// Implements Factorio's SteamContextInterface::unlockAchievement (and setStat when present) at runtime via LD_PRELOAD,
// forwarding framed binary events to Pocket Foundry's JavaSteam bridge over a non-blocking Unix domain socket.
//
// Standalone Linux Factorio binaries have no Steam runtime or libsteam_api.so; GlobalContext::init() instantiates the
// base stub class SteamContextInterface in .data.rel.ro (GNU_RELRO) whose unlockAchievement and setStat methods are
// single-instruction no-ops (`ret`). All unlock sites (Achievement::onGainedLocal, Achievement::onGainedGlobal, and
// AchievementPrototype::onGained) invoke vtable->unlockAchievement(this, name) directly without checking
// isSteamApiInitialized(), so replacing those vtable slots is sufficient and avoids flipping isSteamApiInitialized()
// (which would send Steam Cloud and multiplayer paths into unimplemented stubs). Modded-game filtering is handled on
// the Java side by inspecting mods/mod-list.json on every event.
#define _GNU_SOURCE
#include "pocketfoundry-steam-protocol.h"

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
#include <sys/un.h>
#include <unistd.h>

#define VTABLE_SYM "_ZTV21SteamContextInterface"
#define UNLOCK_SYM "_ZN21SteamContextInterface17unlockAchievementEPKc"
#define SET_STAT_SYM "_ZN21SteamContextInterface7setStatEPKci"

static union {
    struct sockaddr sa;
    struct sockaddr_un un;
} sock_addr;
static socklen_t sock_addrlen;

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

static int send_event(const uint8_t* frame, size_t len) {
    if (sock_addrlen == 0) {
        errno = EINVAL;
        return 0;
    }
    const int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return 0;

    int rc;
    do {
        rc = connect(fd, &sock_addr.sa, sock_addrlen);
    } while (rc < 0 && errno == EINTR);

    int ok = 0;
    int err = 0;
    if (rc == 0) {
        size_t sent = 0;
        while (sent < len) {
            const ssize_t n = send(fd, frame + sent, len - sent, MSG_NOSIGNAL | MSG_DONTWAIT);
            if (n < 0) {
                if (errno == EINTR) continue;
                err = errno;
                break;
            }
            if (n == 0) {
                err = EPIPE;
                break;
            }
            sent += (size_t)n;
        }
        ok = sent == len;
    } else {
        err = errno;
    }
    close(fd);
    if (!ok) errno = err;
    return ok;
}

static void hook_unlock_achievement(void* self, const char* name) {
    (void)self;
    const int saved_errno = errno;
    size_t id_len = 0;
    if (valid_id(name, &id_len)) {
        uint8_t frame[PF_STEAM_MAX_FRAME_SIZE];
        const size_t frame_len = pf_steam_encode_unlock(frame, sizeof frame, name, id_len);
        if (frame_len > 0) {
            if (send_event(frame, frame_len)) {
                fprintf(stderr, "Steam achievements: unlock %s\n", name);
            } else {
                fprintf(stderr, "Steam achievements: unlock %s failed to send: %s\n", name, strerror(errno));
            }
        }
    }
    errno = saved_errno;
}

static void hook_set_stat(void* self, const char* name, int value) {
    (void)self;
    const int saved_errno = errno;
    size_t id_len = 0;
    if (valid_id(name, &id_len)) {
        uint8_t frame[PF_STEAM_MAX_FRAME_SIZE];
        const size_t frame_len = pf_steam_encode_stat(frame, sizeof frame, name, id_len, (int32_t)value);
        if (frame_len > 0) (void)send_event(frame, frame_len);
    }
    errno = saved_errno;
}

struct main_obj {
    uintptr_t base;
    uintptr_t first_load_va;
    uintptr_t first_load_off;
    int has_load;
};

static int first_object(struct dl_phdr_info* info, size_t size, void* out) {
    (void)size;
    struct main_obj* obj = (struct main_obj*)out;
    if (!info->dlpi_phdr) return 1;
    obj->base = info->dlpi_addr;
    for (ElfW(Half) i = 0; i < info->dlpi_phnum; i++) {
        if (info->dlpi_phdr[i].p_type == PT_LOAD && info->dlpi_phdr[i].p_filesz > 0) {
            obj->first_load_va = info->dlpi_phdr[i].p_vaddr;
            obj->first_load_off = info->dlpi_phdr[i].p_offset;
            obj->has_load = 1;
            break;
        }
    }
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

static int parse_maps_line(const char* line, struct map_entry* entry) {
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
    entry->path = *p ? p : NULL;
    return 1;
}

static int dispatch_maps_line(
    char* line,
    size_t line_len,
    int (*cb)(const struct map_entry*, void*),
    void* ctx
) {
    line[line_len] = '\0';
    struct map_entry entry;
    return parse_maps_line(line, &entry) && cb(&entry, ctx);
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
                if (!overflow && line_len > 0 && dispatch_maps_line(line, line_len, cb, ctx)) {
                    stopped = 1;
                    goto done;
                }
                line_len = 0;
                overflow = 0;
            } else if (!overflow) {
                if (line_len + 1 < sizeof line) line[line_len++] = ch;
                else overflow = 1;
            }
        }
    }
    if (!stopped && !overflow && line_len > 0 && dispatch_maps_line(line, line_len, cb, ctx)) {
        stopped = 1;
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
    if (!entry->path || entry->path[0] != '/') return 0;
    if (q->target_lo < entry->lo || q->target_lo >= entry->hi) return 0;
    uintptr_t mapped_off = 0;
    if (__builtin_add_overflow(entry->offset, q->target_lo - entry->lo, &mapped_off) ||
        mapped_off != q->target_off) {
        return 0;
    }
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

struct vma_range_query {
    uintptr_t cursor;
    uintptr_t end;
    int writable;
    int bad;
};

static int match_vma_readable_nonexec(const struct map_entry* entry, void* ctx) {
    struct vma_range_query* q = (struct vma_range_query*)ctx;
    if (entry->hi <= q->cursor) return 0;
    if (entry->lo > q->cursor || !entry->readable || entry->executable) {
        q->bad = 1;
        return 1;
    }
    q->writable &= entry->writable;
    q->cursor = entry->hi;
    return q->cursor >= q->end;
}

static int vma_range_readable_nonexec(uintptr_t addr, size_t size, int* writable_out) {
    uintptr_t end = 0;
    if (size == 0 || __builtin_add_overflow(addr, size, &end)) return 0;
    struct vma_range_query q = {addr, end, 1, 0};
    if (!scan_proc_maps(match_vma_readable_nonexec, &q) || q.bad || q.cursor < q.end) return 0;
    if (writable_out) *writable_out = q.writable;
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

    Elf64_Ehdr eh;
    memcpy(&eh, file, sizeof eh);
    if (memcmp(eh.e_ident, ELFMAG, SELFMAG) != 0 ||
        eh.e_ident[EI_CLASS] != ELFCLASS64 ||
        eh.e_ident[EI_DATA] != ELFDATA2LSB ||
        eh.e_shentsize != sizeof(Elf64_Shdr) ||
        eh.e_shoff == 0) {
        goto out;
    }
    const size_t shoff = (size_t)eh.e_shoff;
    size_t shnum = eh.e_shnum;
    if (shnum == 0 && range_ok(file_size, shoff, sizeof(Elf64_Shdr))) {
        Elf64_Shdr sh0;
        memcpy(&sh0, file + shoff, sizeof sh0);
        shnum = (size_t)sh0.sh_size;
    }
    size_t sh_table_size = 0;
    if (shnum == 0 ||
        __builtin_mul_overflow(shnum, sizeof(Elf64_Shdr), &sh_table_size) ||
        !range_ok(file_size, shoff, sh_table_size)) {
        goto out;
    }

    for (size_t s = 0; s < shnum; s++) {
        Elf64_Shdr sh;
        memcpy(&sh, file + shoff + s * sizeof sh, sizeof sh);
        if (sh.sh_type != SHT_SYMTAB) continue;
        if (sh.sh_link >= shnum || sh.sh_entsize != sizeof(Elf64_Sym)) continue;
        Elf64_Shdr str_sh;
        memcpy(&str_sh, file + shoff + (size_t)sh.sh_link * sizeof str_sh, sizeof str_sh);
        if (str_sh.sh_type != SHT_STRTAB) continue;
        if (!range_ok(file_size, (size_t)sh.sh_offset, (size_t)sh.sh_size) ||
            !range_ok(file_size, (size_t)str_sh.sh_offset, (size_t)str_sh.sh_size)) {
            continue;
        }
        const uint8_t* sym_base = file + (size_t)sh.sh_offset;
        const char* names = (const char*)(file + (size_t)str_sh.sh_offset);
        const size_t str_size = (size_t)str_sh.sh_size;
        const int strtab_nul = str_size > 0 && names[str_size - 1] == '\0';
        const size_t count = (size_t)sh.sh_size / sizeof(Elf64_Sym);
        for (size_t i = 0; i < count && !(out_syms->has_vtable && out_syms->has_unlock && out_syms->has_set_stat); i++) {
            Elf64_Sym sym;
            memcpy(&sym, sym_base + i * sizeof sym, sizeof sym);
            if (sym.st_shndx == SHN_UNDEF ||
                (sym.st_shndx >= SHN_LORESERVE && sym.st_shndx != SHN_XINDEX) ||
                sym.st_value == 0) {
                continue;
            }
            const unsigned char type = ELF64_ST_TYPE(sym.st_info);
            const int want_vtable = !out_syms->has_vtable && type == STT_OBJECT && sym.st_size >= 3 * sizeof(uintptr_t);
            const int want_unlock = !out_syms->has_unlock && type == STT_FUNC;
            const int want_set_stat = !out_syms->has_set_stat && type == STT_FUNC;
            if (!want_vtable && !want_unlock && !want_set_stat) continue;

            const size_t name_off = sym.st_name;
            if (name_off >= str_size) continue;
            const char* name = names + name_off;
            if (!strtab_nul && !memchr(name, '\0', str_size - name_off)) continue;

            if (want_vtable && strcmp(name, VTABLE_SYM) == 0) {
                out_syms->vtable_va = (uintptr_t)sym.st_value;
                out_syms->vtable_size = (size_t)sym.st_size;
                out_syms->has_vtable = 1;
            } else if (want_unlock && strcmp(name, UNLOCK_SYM) == 0) {
                out_syms->unlock_va = (uintptr_t)sym.st_value;
                out_syms->has_unlock = 1;
            } else if (want_set_stat && strcmp(name, SET_STAT_SYM) == 0) {
                out_syms->set_stat_va = (uintptr_t)sym.st_value;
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
    uintptr_t page,
    size_t* out_slot
) {
    // Skip Itanium ABI offset-to-top (slot 0) and typeinfo pointer (slot 1). Require a unique slot match so
    // ICF-folded identical `ret` stubs cannot patch an ambiguous virtual method.
    size_t hit = nslots;
    size_t matches = 0;
    for (size_t i = 2; i < nslots; i++) {
        if (slots[i] == target) {
            hit = i;
            matches++;
        }
    }
    if (matches != 1) return 0;

    const uintptr_t slot_addr = (uintptr_t)&slots[hit];
    int w = 0;
    if (!vma_range_readable_nonexec(slot_addr, sizeof(uintptr_t), &w)) {
        fprintf(stderr, "Steam achievements: unexpected vtable slot permissions\n");
        return 0;
    }

    // Aligned uintptr_t slots never cross a page boundary; only toggle permissions if the kernel mapped the page
    // read-only, keeping partial-page RELRO tail pages (e.g. 4 KB RELRO on a 16 KB page device) writable.
    const uintptr_t page_lo = slot_addr & ~(page - 1);
    if (!w && mprotect((void*)page_lo, (size_t)page, PROT_READ | PROT_WRITE) != 0) {
        fprintf(stderr, "Steam achievements: mprotect RW failed: %s\n", strerror(errno));
        return 0;
    }
    __atomic_store_n(&slots[hit], replacement, __ATOMIC_RELEASE);
    if (!w && mprotect((void*)page_lo, (size_t)page, PROT_READ) != 0) {
        fprintf(stderr, "Steam achievements: mprotect RO failed: %s\n", strerror(errno));
    }
    if (out_slot) *out_slot = hit;
    return 1;
}

static void install_hook(void) {
    const long sc_page = sysconf(_SC_PAGESIZE);
    if (sc_page <= 0) return;
    const uintptr_t page = (uintptr_t)sc_page;

    struct main_obj obj = {0};
    dl_iterate_phdr(first_object, &obj);
    if (!obj.has_load) return;

    const uintptr_t load_lo = (obj.base + obj.first_load_va) & ~(page - 1);
    const uintptr_t load_off = obj.first_load_off & ~(page - 1);

    char path[PATH_MAX];
    if (!find_program_path(load_lo, load_off, path, sizeof path)) return;

    struct found_syms syms;
    if (!find_symbols(path, &syms)) {
        fprintf(stderr, "Steam achievements: symbols not found in %s\n", path);
        return;
    }

    const uintptr_t vtable_addr = obj.base + syms.vtable_va;
    const uintptr_t unlock_target = obj.base + syms.unlock_va;
    if ((vtable_addr & (sizeof(uintptr_t) - 1)) != 0 ||
        !vma_range_readable_nonexec(vtable_addr, syms.vtable_size, NULL)) {
        fprintf(stderr, "Steam achievements: vtable VMA not readable non-exec\n");
        return;
    }

    uintptr_t* slots = (uintptr_t*)vtable_addr;
    const size_t nslots = syms.vtable_size / sizeof(uintptr_t);
    size_t unlock_slot = 0;
    if (!patch_vtable_slot(
            slots,
            nslots,
            unlock_target,
            (uintptr_t)&hook_unlock_achievement,
            page,
            &unlock_slot)) {
        fprintf(stderr, "Steam achievements: unlockAchievement slot not found in vtable\n");
        return;
    }
    fprintf(stderr, "Steam achievements: hooked SteamContextInterface::unlockAchievement (slot %zu)\n", unlock_slot);

    if (syms.has_set_stat && syms.set_stat_va != syms.unlock_va) {
        size_t stat_slot = 0;
        if (patch_vtable_slot(
                slots,
                nslots,
                obj.base + syms.set_stat_va,
                (uintptr_t)&hook_set_stat,
                page,
                &stat_slot)) {
            fprintf(stderr, "Steam achievements: hooked SteamContextInterface::setStat (slot %zu)\n", stat_slot);
        }
    }
}

__attribute__((constructor)) static void start(void) {
    const char* path = getenv(PF_STEAM_SOCKET_ENV);
    if (!path || !*path) return;
    const size_t len = strlen(path);
    if (len >= sizeof sock_addr.un.sun_path) {
        fprintf(stderr, "Steam achievements: socket path too long\n");
        return;
    }
    sock_addr.un.sun_family = AF_UNIX;
    memcpy(sock_addr.un.sun_path, path, len + 1);
    sock_addrlen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + len + 1);
    install_hook();
}
