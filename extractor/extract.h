// Finds the textures inside a decrypted 3DS game and names them the way Azahar does.
// Shared by the Android app and (as a DLL) the PC app. Needs zstd and miniz.
#pragma once
#include <cstdint>
#ifdef _WIN32
#define TX_API extern "C" __declspec(dllexport)
#else
#define TX_API extern "C"
#endif

struct TxInfo {
    char id[17];              // title id, 16 hex digits: the emulator's folder name
    char name[384];           // UTF-8
    uint8_t icon[48 * 48 * 4];
    int32_t hasIcon;
};

// rgba is w*h*4. Return 0 to stop.
typedef int (*TxTexture)(void *user, const char *name, int w, int h, const uint8_t *rgba);
typedef int (*TxProgress)(void *user, int percent, int found);

// path is UTF-8. Both return 0 when fine, otherwise a negative error (see tx_error).
TX_API int tx_info(const char *path, TxInfo *out);
TX_API int tx_extract(const char *path, TxTexture texture, TxProgress progress, void *user);
TX_API const char *tx_error(int code);
