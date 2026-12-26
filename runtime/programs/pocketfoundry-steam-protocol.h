// Shared wire protocol for events sent from libpocketfoundry-steam.so to SteamAchievementBridge.
//
// Each message is a 2-byte little-endian body length followed by the body:
//   UNLOCK: [len_lo, len_hi, event=1, mode, id bytes...]
//   STAT:   [len_lo, len_hi, event=2, mode, val_b0, val_b1, val_b2, val_b3, name bytes...]
#ifndef POCKETFOUNDRY_STEAM_PROTOCOL_H
#define POCKETFOUNDRY_STEAM_PROTOCOL_H

#include <stddef.h>
#include <stdint.h>
#include <string.h>

#define PF_STEAM_SOCKET_ENV "POCKETFOUNDRY_STEAM"
#define PF_STEAM_MAX_ID_LEN 128
#define PF_STEAM_MAX_BODY_LEN 256
#define PF_STEAM_HEADER_SIZE 2

#define PF_STEAM_EVENT_UNLOCK 1
#define PF_STEAM_EVENT_STAT 2

#define PF_STEAM_MODE_UNKNOWN 0
#define PF_STEAM_MODE_VANILLA 1
#define PF_STEAM_MODE_MODDED 2

#define PF_STEAM_UNLOCK_PREFIX_SIZE 2
#define PF_STEAM_STAT_PREFIX_SIZE 6
#define PF_STEAM_MAX_FRAME_SIZE (PF_STEAM_HEADER_SIZE + PF_STEAM_STAT_PREFIX_SIZE + PF_STEAM_MAX_ID_LEN)

static inline size_t pf_steam_encode_unlock(
    uint8_t* out,
    size_t cap,
    uint8_t mode,
    const char* id,
    size_t id_len
) {
    if (!out || !id || id_len == 0 || id_len > PF_STEAM_MAX_ID_LEN) return 0;
    const size_t body_len = PF_STEAM_UNLOCK_PREFIX_SIZE + id_len;
    const size_t total = PF_STEAM_HEADER_SIZE + body_len;
    if (body_len > PF_STEAM_MAX_BODY_LEN || total > cap) return 0;
    out[0] = (uint8_t)(body_len & 0xFFu);
    out[1] = (uint8_t)((body_len >> 8) & 0xFFu);
    out[2] = (uint8_t)PF_STEAM_EVENT_UNLOCK;
    out[3] = mode;
    memcpy(out + 4, id, id_len);
    return total;
}

static inline size_t pf_steam_encode_stat(
    uint8_t* out,
    size_t cap,
    uint8_t mode,
    const char* name,
    size_t name_len,
    int32_t value
) {
    if (!out || !name || name_len == 0 || name_len > PF_STEAM_MAX_ID_LEN) return 0;
    const size_t body_len = PF_STEAM_STAT_PREFIX_SIZE + name_len;
    const size_t total = PF_STEAM_HEADER_SIZE + body_len;
    if (body_len > PF_STEAM_MAX_BODY_LEN || total > cap) return 0;
    const uint32_t u = (uint32_t)value;
    out[0] = (uint8_t)(body_len & 0xFFu);
    out[1] = (uint8_t)((body_len >> 8) & 0xFFu);
    out[2] = (uint8_t)PF_STEAM_EVENT_STAT;
    out[3] = mode;
    out[4] = (uint8_t)(u & 0xFFu);
    out[5] = (uint8_t)((u >> 8) & 0xFFu);
    out[6] = (uint8_t)((u >> 16) & 0xFFu);
    out[7] = (uint8_t)((u >> 24) & 0xFFu);
    memcpy(out + 8, name, name_len);
    return total;
}

#endif
