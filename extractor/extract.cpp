#include "extract.h"
#include "cityhash.h"
#include <miniz.h>
#include <zstd.h>
#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <unordered_set>
#include <vector>
#ifdef _WIN32
#define NOMINMAX
#include <windows.h>
#else
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

namespace {
using u8 = uint8_t; using u16 = uint16_t; using u32 = uint32_t; using u64 = uint64_t;

enum { ERR_OPEN = -1, ERR_TYPE = -2, ERR_ENCRYPTED = -3, ERR_DAMAGED = -4, ERR_STOPPED = -5, ERR_SPACE = -6 };

// A bounds-checked view: reading past the end gives zeros instead of crashing.
struct View {
    const u8 *p = nullptr;
    u64 n = 0;
    bool has(u64 o, u64 len) const { return o <= n && len <= n - o; }
    View sub(u64 o, u64 len) const { return has(o, len) ? View{p + o, len} : View{}; }
    View from(u64 o) const { return o <= n ? View{p + o, n - o} : View{}; }
    u8 b(u64 o) const { return o < n ? p[o] : 0; }
    u16 h(u64 o) const { return (u16)(b(o) | b(o + 1) << 8); }
    u32 w(u64 o) const { return has(o, 4) ? (u32)p[o] | (u32)p[o + 1] << 8 | (u32)p[o + 2] << 16 | (u32)p[o + 3] << 24 : 0; }
    u64 d(u64 o) const { return w(o) | (u64)w(o + 4) << 32; }
    u32 be(u64 o) const { return (u32)b(o) << 24 | b(o + 1) << 16 | b(o + 2) << 8 | b(o + 3); }
    bool is(u64 o, const char *m) const { return has(o, strlen(m)) && !memcmp(p + o, m, strlen(m)); }
};

struct Mapped {                       // the game is mapped, not loaded: phones cannot hold 4 GB
    View v;
#ifdef _WIN32
    HANDLE f = INVALID_HANDLE_VALUE, m = nullptr;
    explicit Mapped(const char *path) {
        std::wstring w(MultiByteToWideChar(CP_UTF8, 0, path, -1, nullptr, 0), 0);
        MultiByteToWideChar(CP_UTF8, 0, path, -1, &w[0], (int)w.size());
        f = CreateFileW(w.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, 0, nullptr);
        LARGE_INTEGER s{};
        if (f == INVALID_HANDLE_VALUE || !GetFileSizeEx(f, &s) || !s.QuadPart) return;
        m = CreateFileMappingW(f, nullptr, PAGE_READONLY, 0, 0, nullptr);
        if (!m) return;
        v.p = (const u8 *)MapViewOfFile(m, FILE_MAP_READ, 0, 0, 0);
        v.n = v.p ? (u64)s.QuadPart : 0;
    }
    ~Mapped() { if (v.p) UnmapViewOfFile(v.p); if (m) CloseHandle(m); if (f != INVALID_HANDLE_VALUE) CloseHandle(f); }
#else
    explicit Mapped(const char *path) {
        // "fd:12" is a file that is already open (Android gives apps no paths)
        int f = !strncmp(path, "fd:", 3) ? dup(atoi(path + 3)) : open(path, O_RDONLY);
        struct stat s{};
        if (f >= 0 && !fstat(f, &s) && s.st_size > 0) {
            void *a = mmap(nullptr, s.st_size, PROT_READ, MAP_PRIVATE, f, 0);
            if (a != MAP_FAILED) v = {(const u8 *)a, (u64)s.st_size};
        }
        if (f >= 0) close(f);
    }
    ~Mapped() { if (v.p) munmap((void *)v.p, v.n); }
#endif
    Mapped(const Mapped &) = delete;
};

u64 up(u64 v, u64 a) { return (v + a - 1) / a * a; }

// ---------------------------------------------------------------- game container
// Bytes of the game: a piece of the mapped file, or unpacked into memory, or into a deleted
// temporary file when big (phones cannot hold a 1 GB archive in memory).
struct Block {
    View v;
    std::vector<u8> own;
#ifdef _WIN32
    HANDLE f = INVALID_HANDLE_VALUE, m = nullptr;
    bool temp(u64) {
        wchar_t dir[MAX_PATH + 1], name[MAX_PATH + 1];
        if (!GetTempPathW(MAX_PATH, dir) || !GetTempFileNameW(dir, L"tex", 0, name)) return false;
        f = CreateFileW(name, GENERIC_READ | GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, FILE_ATTRIBUTE_TEMPORARY | FILE_FLAG_DELETE_ON_CLOSE, nullptr);
        return f != INVALID_HANDLE_VALUE;
    }
    bool add(const u8 *p, u64 n) { DWORD d; return WriteFile(f, p, (DWORD)n, &d, nullptr) && d == n; }
    bool map(u64 n) {
        m = CreateFileMappingW(f, nullptr, PAGE_READONLY, 0, 0, nullptr);
        v.p = m ? (const u8 *)MapViewOfFile(m, FILE_MAP_READ, 0, 0, 0) : nullptr;
        v.n = v.p ? n : 0;
        return v.p;
    }
    void clear() {
        if (m) { if (v.p) UnmapViewOfFile(v.p); CloseHandle(m); m = nullptr; }
        if (f != INVALID_HANDLE_VALUE) { CloseHandle(f); f = INVALID_HANDLE_VALUE; }
        v = {};
    }
#else
    int f = -1;
    bool mapped = false;
    bool temp(u64) {
        const char *d = getenv("TMPDIR");
        std::string name = std::string(d ? d : "/tmp") + "/texXXXXXX";
        f = mkstemp(&name[0]);
        if (f >= 0) unlink(name.c_str());
        return f >= 0;
    }
    bool add(const u8 *p, u64 n) {
        while (n) { ssize_t d = write(f, p, n); if (d <= 0) return false; p += d; n -= d; }
        return true;
    }
    bool map(u64 n) {
        void *a = mmap(nullptr, n, PROT_READ, MAP_PRIVATE, f, 0);
        if (a == MAP_FAILED) return false;
        v = {(const u8 *)a, n};
        return mapped = true;
    }
    void clear() {
        if (mapped) munmap((void *)v.p, v.n);
        if (f >= 0) close(f);
        mapped = false; f = -1; v = {};
    }
#endif
    Block() = default;
    Block(const Block &) = delete;
    ~Block() { clear(); }
};

// The game file. Azahar's compressed files (.zcci, .zcia, .zcxi: "Z3DS") are a zstd stream cut
// into frames, with a table of the frames at the end, so any part can be read on its own.
struct Rom {
    Mapped file;
    u64 size = 0;
    int error = 0;

    explicit Rom(const char *path) : file(path) {
        const View &v = file.v;
        if (!v.p) { error = ERR_OPEN; return; }
        size = v.n;
        if (!v.is(0, "Z3DS")) return;
        error = ERR_DAMAGED;
        u64 at = (u64)v.h(10) + v.w(12), len = v.d(16);
        z = v.sub(at, len);
        size = v.d(24);
        if (z.n < 17 || z.w(z.n - 4) != 0x8F92EAB1) return;
        u32 n = z.w(z.n - 9), entry = z.b(z.n - 5) & 0x80 ? 12 : 8;
        u64 table = (u64)n * entry + 9;
        if (!n || table + 8 > z.n || z.w(z.n - table - 8) != 0x184D2A5E) return;
        u64 c = 0, d = 0, e = z.n - table;
        frames.reserve((size_t)n + 1);
        for (u32 i = 0; i < n; i++, e += entry) {
            frames.push_back({c, d});
            u32 a = z.w(e), b = z.w(e + 4);
            if (b > 64u << 20) return;
            c += a; d += b;
        }
        frames.push_back({c, d});
        if (c > z.n || d < size) return;
        ctx = ZSTD_createDCtx();
        error = ctx ? 0 : ERR_DAMAGED;
    }
    ~Rom() { ZSTD_freeDCtx(ctx); }

    /** Leaves b empty when that part does not exist. */
    int get(u64 off, u64 len, Block &b) {
        b.clear();
        if (off > size || len > size - off || !len) return 0;
        if (!ctx) { b.v = file.v.sub(off, len); return 0; }
        bool big = len > 64u << 20;
        if (big) { if (!b.temp(len)) return ERR_SPACE; b.own.clear(); b.own.shrink_to_fit(); }
        else b.own.resize((size_t)len);
        size_t i = std::upper_bound(frames.begin(), frames.end(), off, [](u64 o, const Frame &f) { return o < f.d; }) - frames.begin() - 1;
        for (u64 done = 0; done < len; i++) {
            if (i + 1 >= frames.size()) return ERR_DAMAGED;
            u64 n = frames[i + 1].d - frames[i].d;
            if (!n) continue;
            if (held != i) {
                held = ~(size_t)0;
                cache.resize((size_t)n);
                size_t r = ZSTD_decompressDCtx(ctx, cache.data(), (size_t)n, z.p + frames[i].c, (size_t)(frames[i + 1].c - frames[i].c));
                if (ZSTD_isError(r) || r != n) return ERR_DAMAGED;
                held = i;
            }
            u64 from = off + done - frames[i].d, part = std::min(n - from, len - done);
            if (!big) memcpy(&b.own[(size_t)done], &cache[(size_t)from], (size_t)part);
            else if (!b.add(&cache[(size_t)from], part)) { b.clear(); return ERR_SPACE; }
            done += part;
        }
        if (!big) b.v = {b.own.data(), len};
        else if (!b.map(len)) return ERR_SPACE;
        return 0;
    }

private:
    struct Frame { u64 c, d; };
    View z;
    std::vector<Frame> frames;
    std::vector<u8> cache;
    size_t held = ~(size_t)0;
    ZSTD_DCtx *ctx = nullptr;
};

/** Finds the game's main part and reads its 0x200 byte header. */
int findNcch(Rom &rom, u64 &at, Block &head) {
    if (rom.error) return rom.error;
    Block b;
    if (int e = rom.get(0, std::min<u64>(rom.size, 0x2020), b)) return e;
    const View &v = b.v;
    bool cia = false;
    if (v.is(0x100, "NCSD")) at = (u64)v.w(0x120) * 0x200;
    else if (v.is(0x100, "NCCH")) at = 0;
    else if (v.w(0) == 0x2020 && v.w(8) && v.w(0xC) && v.w(0x10)) {
        at = up(0x2020, 64);
        for (int i : {8, 0xC, 0x10}) at = up(at + v.w(i), 64);
        cia = true;
    } else return ERR_TYPE;
    if (int e = rom.get(at, 0x200, head)) return e;
    return head.v.is(0x100, "NCCH") ? 0 : cia ? ERR_ENCRYPTED : ERR_DAMAGED;
}

int smdh(Rom &rom, u64 at, const View &c, Block &out) {
    Block e;
    u64 exefs = at + (u64)c.w(0x1A0) * 0x200, size = (u64)c.w(0x1A4) * 0x200;
    if (int r = rom.get(exefs, size ? 0x200 : 0, e)) return r;
    for (int i = 0; i < 10; i++)
        if (e.v.is(i * 16, "icon")) {
            u64 o = 0x200ull + e.v.w(i * 16 + 8), n = e.v.w(i * 16 + 12);
            if (o + n > size || n > 1 << 20) continue;
            if (int r = rom.get(exefs + o, n, out)) return r;
            if (out.v.is(0, "SMDH")) return 0;
        }
    out.clear();
    return 0;
}

std::string utf8(const View &v, u64 o, int chars) {
    std::string r;
    for (int i = 0; i < chars; i++) {
        u32 c = v.h(o + i * 2);
        if (!c) break;
        if (c >= 0xD800 && c < 0xDC00 && i + 1 < chars) c = 0x10000 + ((c - 0xD800) << 10) + (v.h(o + ++i * 2) - 0xDC00);
        if (c < 32) c = ' ';
        if (c < 0x80) r += (char)c;
        else if (c < 0x800) { r += (char)(0xC0 | c >> 6); r += (char)(0x80 | (c & 63)); }
        else if (c < 0x10000) { r += (char)(0xE0 | c >> 12); r += (char)(0x80 | (c >> 6 & 63)); r += (char)(0x80 | (c & 63)); }
        else { r += (char)(0xF0 | c >> 18); r += (char)(0x80 | (c >> 12 & 63)); r += (char)(0x80 | (c >> 6 & 63)); r += (char)(0x80 | (c & 63)); }
    }
    return r;
}

// ---------------------------------------------------------------- texture decoding
enum Fmt { RGBA8, RGB8, RGB5A1, RGB565, RGBA4, IA8, RG8, I8, A8, IA4, I4, A4, ETC1, ETC1A4, NONE = -1 };
const int BPP[] = {32, 24, 16, 16, 16, 16, 16, 8, 8, 8, 4, 4, 4, 8};

int clamp8(int v) { return v < 0 ? 0 : v > 255 ? 255 : v; }

void etc1(u64 c, u8 out[16][4]) {                // out[y * 4 + x]
    static const int T[8][2] = {{2, 8}, {5, 17}, {9, 29}, {13, 42}, {18, 60}, {24, 80}, {33, 106}, {47, 183}};
    bool flip = c >> 32 & 1, diff = c >> 33 & 1;
    int tab[2] = {(int)(c >> 37 & 7), (int)(c >> 34 & 7)}, base[2][3];
    for (int k = 0; k < 3; k++) {
        int s = 56 - k * 8;
        if (diff) {
            int a = c >> (s + 3) & 31, d = c >> s & 7;
            int b = (a + (d >= 4 ? d - 8 : d)) & 31;
            base[0][k] = a << 3 | a >> 2;
            base[1][k] = b << 3 | b >> 2;
        } else {
            base[0][k] = (int)(c >> (s + 4) & 15) * 17;
            base[1][k] = (int)(c >> s & 15) * 17;
        }
    }
    for (int x = 0; x < 4; x++)
        for (int y = 0; y < 4; y++) {
            int i = x * 4 + y, half = (flip ? y : x) >= 2;
            int m = T[tab[half]][c >> i & 1];
            if (c >> (i + 16) & 1) m = -m;
            for (int k = 0; k < 3; k++) out[y * 4 + x][k] = (u8)clamp8(base[half][k] + m);
            out[y * 4 + x][3] = 255;
        }
}

void decode(const u8 *s, int w, int h, int f, std::vector<u8> &out) {
    out.resize((size_t)w * h * 4);
    auto five = [](int v) { v &= 31; return (u8)(v << 3 | v >> 2); };
    for (int ty = 0; ty < h; ty += 8)
        for (int tx = 0; tx < w; tx += 8, s += BPP[f] * 8) {
            if (f == ETC1 || f == ETC1A4) {
                const u8 *p = s;
                for (int b = 0; b < 4; b++) {
                    u64 a = ~0ull, c = 0;
                    if (f == ETC1A4) { memcpy(&a, p, 8); p += 8; }
                    memcpy(&c, p, 8);
                    p += 8;
                    u8 px[16][4];
                    etc1(c, px);
                    for (int y = 0; y < 4; y++)
                        for (int x = 0; x < 4; x++) {
                            px[y * 4 + x][3] = (u8)((a >> ((x * 4 + y) * 4) & 15) * 17);
                            memcpy(&out[((size_t)(ty + (b >> 1) * 4 + y) * w + tx + (b & 1) * 4 + x) * 4], px[y * 4 + x], 4);
                        }
                }
                continue;
            }
            for (int i = 0; i < 64; i++) {
                int x = (i & 1) | (i >> 1 & 2) | (i >> 2 & 4), y = (i >> 1 & 1) | (i >> 2 & 2) | (i >> 3 & 4);
                u8 *q = &out[((size_t)(ty + y) * w + tx + x) * 4];
                const u8 *p = s + i * BPP[f] / 8;
                int v = BPP[f] == 16 ? p[0] | p[1] << 8 : p[0], n = i & 1 ? p[0] >> 4 : p[0] & 15;
                switch (f) {
                case RGBA8: q[0] = p[3]; q[1] = p[2]; q[2] = p[1]; q[3] = p[0]; break;
                case RGB8: q[0] = p[2]; q[1] = p[1]; q[2] = p[0]; q[3] = 255; break;
                case RGB5A1: q[0] = five(v >> 11); q[1] = five(v >> 6); q[2] = five(v >> 1); q[3] = v & 1 ? 255 : 0; break;
                case RGB565: { int g = v >> 5 & 63; q[0] = five(v >> 11); q[1] = (u8)(g << 2 | g >> 4); q[2] = five(v); q[3] = 255; break; }
                case RGBA4: q[0] = (u8)((v >> 12) * 17); q[1] = (u8)((v >> 8 & 15) * 17); q[2] = (u8)((v >> 4 & 15) * 17); q[3] = (u8)((v & 15) * 17); break;
                case IA8: q[0] = q[1] = q[2] = p[1]; q[3] = p[0]; break;
                case RG8: q[0] = p[1]; q[1] = p[0]; q[2] = 0; q[3] = 255; break;
                case I8: q[0] = q[1] = q[2] = p[0]; q[3] = 255; break;
                case A8: q[0] = q[1] = q[2] = 0; q[3] = p[0]; break;
                case IA4: q[0] = q[1] = q[2] = (u8)((p[0] >> 4) * 17); q[3] = (u8)((p[0] & 15) * 17); break;
                case I4: q[0] = q[1] = q[2] = (u8)(n * 17); q[3] = 255; break;
                case A4: q[0] = q[1] = q[2] = 0; q[3] = (u8)(n * 17); break;
                }
            }
        }
}

int glFormat(u32 fmt, u32 type) {
    fmt &= 0xFFFF; type &= 0xFFFF;
    if (fmt == 0x675A) return ETC1;
    if (fmt == 0x675B) return ETC1A4;
    if (fmt == 0x6752) return type == 0x1401 ? RGBA8 : type == 0x8034 ? RGB5A1 : type == 0x8033 ? RGBA4 : NONE;
    if (fmt == 0x6754) return type == 0x1401 ? RGB8 : type == 0x8363 ? RGB565 : NONE;
    if (fmt == 0x6758) return type == 0x1401 ? IA8 : type == 0x6760 ? IA4 : NONE;
    if (fmt == 0x6759) return RG8;
    if (fmt == 0x6757) return type == 0x1401 ? I8 : type == 0x6761 ? I4 : NONE;
    if (fmt == 0x6756) return type == 0x1401 ? A8 : type == 0x6761 ? A4 : NONE;
    return NONE;
}

// ---------------------------------------------------------------- decompression
const u64 MAX_OUT = 256ull << 20;

bool yaz0(const View &v, std::vector<u8> &o) {
    u64 n = v.be(4), i = 16;
    if (!n || n > MAX_OUT || n / 200 > v.n) return false;
    o.clear(); o.reserve(n);
    while (o.size() < n) {
        if (i >= v.n) return false;
        int code = v.b(i++);
        for (int k = 7; k >= 0 && o.size() < n; k--) {
            if (code >> k & 1) { if (i >= v.n) return false; o.push_back(v.p[i++]); continue; }
            if (!v.has(i, 2)) return false;
            u32 a = v.b(i), b = v.b(i + 1), len = a >> 4, dist = ((a & 15) << 8 | b) + 1;
            i += 2;
            len = len ? len + 2 : v.b(i++) + 0x12u;
            if (dist > o.size()) return false;
            for (; len && o.size() < n; len--) o.push_back(o[o.size() - dist]);
        }
    }
    return true;
}

bool lz(const View &v, std::vector<u8> &o) {              // Nintendo LZ10 / LZ11
    int kind = v.b(0);
    if (kind != 0x10 && kind != 0x11) return false;
    u64 n = v.w(0) >> 8, i = 4;
    if (!n) { n = v.w(4); i = 8; }
    if (n < 0x80 || n > MAX_OUT || n + n / 8 + 16 < v.n || n / 4096 > v.n) return false;
    o.clear(); o.reserve(n);
    while (o.size() < n) {
        if (i >= v.n) return false;
        int flags = v.b(i++);
        for (int k = 7; k >= 0 && o.size() < n; k--) {
            if (!(flags >> k & 1)) { if (i >= v.n) return false; o.push_back(v.p[i++]); continue; }
            if (!v.has(i, 2)) return false;
            u32 a = v.b(i++), b = v.b(i++), len, dist;
            if (kind == 0x10) { len = (a >> 4) + 3; dist = ((a & 15) << 8 | b) + 1; }
            else if (a >> 4 == 0) { u32 c = v.b(i++); len = ((a & 15) << 4 | b >> 4) + 0x11; dist = ((b & 15) << 8 | c) + 1; }
            else if (a >> 4 == 1) {
                u32 c = v.b(i++), d = v.b(i++);
                len = ((a & 15) << 12 | b << 4 | c >> 4) + 0x111; dist = ((c & 15) << 8 | d) + 1;
            } else { len = (a >> 4) + 1; dist = ((a & 15) << 8 | b) + 1; }
            if (dist > o.size()) return false;
            for (; len && o.size() < n; len--) o.push_back(o[o.size() - dist]);
        }
    }
    return true;
}

bool grezzo(const View &v, std::vector<u8> &o) {          // "LzS\x01", used by the Zelda remakes
    u64 n = v.w(8), end = 16 + (u64)v.w(12), i = 16;
    if (!n || n > MAX_OUT || end > v.n) return false;
    o.clear(); o.reserve(n);
    while (o.size() < n && i < end) {
        int flags = v.b(i++);
        for (int k = 0; k < 8 && o.size() < n && i < end; k++) {
            if (flags >> k & 1) { o.push_back(v.p[i++]); continue; }
            u32 a = v.b(i++), b = v.b(i++), len = (b & 15) + 3;
            {
                long long at = (long long)(a | (b & 0xF0) << 4) + 18, pos = (long long)o.size();
                long long src = pos - ((pos - at) & 0xFFF);
                for (; len && o.size() < n; len--, src++) o.push_back(src < 0 ? 0 : o[(size_t)src]);
            }
        }
    }
    return o.size() == n;
}

/** Level-5 (Inazuma Eleven, Yo-kai Watch): the size and kind share one number, then Nintendo's usual methods. */
bool level5(const View &v, std::vector<u8> &o) {
    u32 kind = v.w(0) & 7;
    u64 n = v.w(0) >> 3, i = 4;
    if (n > 16u << 20 || v.n < 4) return false;
    o.clear(); o.reserve(n);
    if (kind == 0) {
        if (!v.has(4, n)) return false;
        o.assign(v.p + 4, v.p + 4 + n);
    } else if (kind == 1) {                              // LZ
        while (o.size() < n) {
            if (i >= v.n) return false;
            int flags = v.b(i++);
            for (int k = 7; k >= 0 && o.size() < n; k--) {
                if (!(flags >> k & 1)) { if (i >= v.n) return false; o.push_back(v.p[i++]); continue; }
                if (!v.has(i, 2)) return false;
                u32 a = v.b(i++), b = v.b(i++), len = (a >> 4) + 3, dist = ((a & 15) << 8 | b) + 1;
                if (dist > o.size()) return false;
                for (; len && o.size() < n; len--) o.push_back(o[o.size() - dist]);
            }
        }
    } else if (kind == 2 || kind == 3) {                 // Huffman, 4 or 8 bits at a time
        const u64 tree = i, root = i + 1;
        i += (v.b(i) + 1ull) * 2;
        u64 node = root;
        int half = -1;
        while (o.size() < n) {
            if (!v.has(i, 4)) return false;
            u32 bits = v.w(i);
            i += 4;
            for (int k = 31; k >= 0 && o.size() < n; k--) {
                int bit = bits >> k & 1, at = v.b(node);
                u64 next = tree + ((node - tree) & ~1ull) + (at & 63) * 2 + 2 + bit;
                if (!(at >> (7 - bit) & 1)) { node = next; continue; }
                node = root;
                int c = v.b(next);
                if (kind == 3) o.push_back((u8)c);
                else if (half < 0) half = c & 15;
                else { o.push_back((u8)(half | c << 4)); half = -1; }
            }
        }
    } else if (kind == 4) {                              // repeated bytes
        while (o.size() < n) {
            if (i >= v.n) return false;
            int c = v.b(i++), len = (c & 127) + (c & 128 ? 3 : 1);
            if (!v.has(i, c & 128 ? 1 : len)) return false;
            for (int k = 0; k < len && o.size() < n; k++) o.push_back(v.p[c & 128 ? i : i + k]);
            i += c & 128 ? 1 : len;
        }
    } else return false;
    return true;
}

/**
 * Unpacks the zlib stream at a position. Returns how many bytes it took up, or 0 when it is not one.
 * Some games leave out its end and checksum, but keep the unpacked size in front of it.
 */
u64 inflate(const View &all, u64 at, std::vector<u8> &o) {
    View v = all.from(at);
    u64 want = 0;
    if (at >= 4) {
        u32 le = all.w(at - 4), be = all.be(at - 4);
        want = (le & 0xFF) == 0x10 ? le >> 8 : le < MAX_OUT ? le : be;
        if (want < 128 || want > MAX_OUT) want = 0;
    }
    tinfl_decompressor d;
    tinfl_init(&d);
    size_t in = 0, out = 0;
    o.resize(1 << 16);
    for (;;) {
        size_t a = (size_t)v.n - in, b = o.size() - out;
        auto s = tinfl_decompress(&d, v.p + in, &a, o.data(), o.data() + out, &b,
                                  TINFL_FLAG_PARSE_ZLIB_HEADER | TINFL_FLAG_USING_NON_WRAPPING_OUTPUT_BUF);
        in += a; out += b;
        if (s == TINFL_STATUS_DONE) { o.resize(out); return in; }       // its checksum was right
        if (want && out >= want) { o.resize((size_t)want); return 2; }
        if (s != TINFL_STATUS_HAS_MORE_OUTPUT || o.size() >= MAX_OUT) return 0;
        o.resize(o.size() * 2);
    }
}

// ---------------------------------------------------------------- finding textures
struct Finder {
    TxTexture texture;
    TxProgress progress;
    void *user;
    bool stop = false;
    int found = 0;
    std::unordered_set<u64> seen;
    std::vector<u8> rgba;

    bool emit(int w, int h, int f, const View &data) {
        auto ok = [](int v) { return v >= 8 && v <= 1024 && !(v & (v - 1)); };
        if (stop || f < 0 || f > ETC1A4 || !ok(w) || !ok(h)) return false;
        u64 size = (u64)w * h * BPP[f] / 8;
        if (data.n < size) return false;
        u64 hash = Common::CityHash64((const char *)data.p, (size_t)size);
        if (!seen.insert(hash).second) return true;
        decode(data.p, w, h, f, rgba);
        bool flat = true;                                 // one single colour: nothing to upscale
        for (size_t i = 4; i < rgba.size() && flat; i += 4) flat = !memcmp(&rgba[i], &rgba[0], 4);
        if (flat) return true;
        char name[64];
        snprintf(name, sizeof name, "tex1_%dx%d_%016llX_%d_mip0.png", w, h, (unsigned long long)hash, f);
        found++;
        if (!texture(user, name, w, h, rgba.data())) stop = true;
        return true;
    }

    void ctpk(const View &v) {
        int n = v.h(6);
        u64 base = v.w(8);
        for (int i = 0; i < n; i++) {
            u64 e = 0x20 + i * 0x20ull;
            emit(v.h(e + 0x10), v.h(e + 0x12), (int)v.w(e + 0xC), v.from(base + v.w(e + 8)));
        }
    }

    void texChunk(const View &v, u64 chunk, u64 data) {   // the 'tex ' list of CTXB and CMB files
        if (!v.is(chunk, "tex ")) return;
        u32 n = std::min<u32>(v.w(chunk + 8), 4096);
        for (u32 i = 0; i < n; i++) {
            u64 e = chunk + 12 + i * 0x24ull;
            emit(v.h(e + 8), v.h(e + 10), glFormat(v.h(e + 12), v.h(e + 14)), v.from(data + v.w(e + 16)));
        }
    }

    void cmb(const View &v) {
        for (u64 o = 0x24; o < 0x40; o += 4)              // the header grew between games
            if (v.w(o) && v.is(v.w(o), "tex ")) {
                // data offset is the last header field: +0x14 after 'tex ' in every version
                texChunk(v, v.w(o), v.w(o + 0x14));
                return;
            }
    }

    void txob(const View &v, u64 p) {                     // CGFX image texture
        u64 at = p + 0x44;
        if (p < 4 || v.w(p - 4) != 0x20000011) return;
        emit((int)v.w(p + 0x18), (int)v.w(p + 0x14), (int)v.w(p + 0x30), v.from(at + v.w(at)));
    }

    void bch(const View &v) {
        int back = v.b(4);
        u64 head = v.w(8), cmds = v.w(0x10), data = v.w(0x14), ext = back > 0x20 ? v.w(0x18) : 0;
        u64 list = head + v.w(head + 0x24);
        u32 n = std::min<u32>(v.w(head + 0x28), 8192);
        for (u32 i = 0; i < n; i++) {
            u64 obj = head + v.w(list + i * 4ull);
            u64 c = cmds + v.w(obj), end = c + std::min<u32>(v.w(obj + 4), 64) * 4ull;
            u32 dim = 0, addr = 0, type = 0xFF;
            bool got = false;
            while (c + 8 <= end) {                        // PICA200 command list
                u32 value = v.w(c), hd = v.w(c + 4), reg = hd & 0xFFFF, extra = hd >> 20 & 0x7FF;
                c += 8;
                for (u32 k = 0;; k++) {
                    u32 r = hd >> 31 ? reg + k : reg;
                    if (r == 0x82) dim = value;
                    if (r == 0x85) { addr = value; got = true; }
                    if (r == 0x8E) type = value;
                    if (k >= extra || c >= end) break;
                    value = v.w(c);
                    c += 4;
                }
                c = cmds + up(c - cmds, 8);
            }
            int f = type != 0xFF ? (int)(type & 15) : v.b(obj + 0x18);
            if (!got || !dim) continue;
            if (!emit(dim >> 16 & 0x7FF, dim & 0x7FF, f, v.from(data + addr)) && ext)
                emit(dim >> 16 & 0x7FF, dim & 0x7FF, f, v.from(ext + addr));
        }
    }

    void layoutImage(const View &v, u64 foot, bool flim) { // BCLIM / BFLIM: header sits after the pixels
        static const int M[] = {I8, A8, IA4, IA8, RG8, RGB565, RGB8, RGB5A1, RGBA4, RGBA8, ETC1, ETC1A4, I4, A4};
        if (!v.is(foot + 0x14, "imag")) return;
        int w = v.h(foot + 0x1C), h = v.h(foot + 0x1E);
        u32 f = flim ? v.b(foot + 0x22) : v.w(foot + 0x20), size = v.w(foot + 0x24);
        int swizzle = flim ? v.b(foot + 0x23) : 0;
        if (flim && f >= 0x12) f -= 6;
        if (f > 13 || size > foot) return;
        auto pow2 = [](int x) { int r = 8; while (r < x) r *= 2; return r; };
        w = pow2(w); h = pow2(h);
        if (swizzle == 4 || swizzle == 8) std::swap(w, h);
        emit(w, h, M[f], v.sub(foot - size, size));
    }

    void font(const View &v) {                            // BCFNT / BFFNT glyph sheets
        u64 t = v.h(6);
        for (int i = 0; i < 4 && !v.is(t, "TGLP"); i++) t += v.w(t + 4) ? v.w(t + 4) : 1 << 30;
        if (!v.is(t, "TGLP")) return;
        u32 size = v.w(t + 0xC), n = v.h(t + 0x10), data = v.w(t + 0x1C);
        for (u32 i = 0; i < n; i++) emit(v.h(t + 0x18), v.h(t + 0x1A), v.h(t + 0x12) & 0x7FFF, v.from(data + (u64)size * i));
    }

    void imgc(const View &v) {                            // Level-5: a list of 8x8 tiles, each stored once. The game keeps pictures sideways
        static const int M[] = {RGBA8, RGBA4, RGB5A1, RGB8, RGB565, NONE, NONE, NONE, NONE, NONE, IA8, RG8, I8, I4, A8, A4};
        int k = v.b(10), f = k < 16 ? M[k] : k == 0x1B ? ETC1 : k == 0x1C ? ETC1A4 : NONE, w = v.h(16), h = v.h(18);
        if (f == NONE || !w || !h || w > 1024 || h > 1024) return;
        u64 at = v.w(0x1C), len = v.w(0x38);
        std::vector<u8> list, tiles;
        if (!level5(v.sub(at, len), list) || !level5(v.sub(at + len, v.w(0x3C)), tiles)) return;
        auto pow2 = [](int x) { int r = 8; while (r < x) r *= 2; return r; };
        int W = pow2(w), H = pow2(h), across = (w + 7) / 8, down = (h + 7) / 8;
        size_t size = BPP[f] * 8;
        std::vector<u8> out((size_t)W * H * BPP[f] / 8);
        const View l{list.data(), list.size()};
        for (int y = 0; y < down; y++)
            for (int x = 0; x < across; x++) {
                u64 e = ((u64)y * across + x) * 2;
                size_t from = l.h(e) * size;                  // 0xFFFF is an empty tile
                if (l.has(e, 2) && l.h(e) != 0xFFFF && from + size <= tiles.size())
                    memcpy(&out[((size_t)x * (H / 8) + y) * size], &tiles[from], size);
            }
        emit(H, W, f, {out.data(), out.size()});
    }

    void gameFreak(const View &v) {
        int f = NONE;
        switch (v.h(0x6C)) {
        case 2: f = RGB565; break; case 3: f = RGB8; break; case 4: f = RGBA8; break; case 0x16: f = RGBA4; break;
        case 0x17: f = RGB5A1; break; case 0x23: f = IA8; break; case 0x24: f = RG8; break; case 0x25: f = I8; break;
        case 0x26: f = A8; break; case 0x27: f = IA4; break; case 0x28: f = I4; break; case 0x29: f = A4; break;
        case 0x2A: f = ETC1; break; case 0x2B: f = ETC1A4; break;
        }
        emit(v.h(0x68), v.h(0x6A), f, v.from(0x80));
    }

    bool unpack(const View &v, int depth) {               // whole-file compression
        std::vector<u8> o;
        if (depth > 6 || v.n < 16) return false;
        bool ok = v.is(0, "Yaz0") ? yaz0(v, o) : v.is(0, "LzS\x01") ? grezzo(v, o) : lz(v, o) || (v.n > 20 && lz(v.from(4), o));
        if (ok) scan({o.data(), o.size()}, depth + 1);
        return ok;
    }

    void garc(const View &v, int depth) {
        u64 fato = v.w(4) & 0xFFFF ? v.h(4) : 0x1C, data = v.w(0x10);
        if (!v.is(fato, "OTAF")) return;
        u64 fatb = fato + v.w(fato + 4);
        if (!v.is(fatb, "BTAF")) return;
        u32 n = v.w(fatb + 8);
        u64 e = fatb + 12;
        for (u32 i = 0; i < n && v.has(e, 4) && !stop; i++) {
            u32 bits = v.w(e);
            e += 4;
            for (int k = 0; k < 32; k++) {
                if (!(bits >> k & 1)) continue;
                u32 a = v.w(e), len = v.w(e + 8);
                e += 12;
                scan(v.sub(data + a, len), depth + 1);
            }
        }
    }

    void sarc(const View &v, int depth) {
        u64 data = v.w(12), t = 0x14;
        if (!v.is(t, "SFAT")) return;
        int n = v.h(t + 6);
        for (int i = 0; i < n && !stop; i++) {
            u64 e = t + 12 + i * 16ull;
            u32 a = v.w(e + 8), b = v.w(e + 12);
            if (b > a) scan(v.sub(data + a, b - a), depth + 1);
        }
    }

    /** Ben 10 menus: a small header (kind, width, height, 0, 0) and the pixels, so the size has to fit exactly. */
    bool menu(const View &v) {
        if (v.w(0) == 0 && v.w(4) == 0x1380 && v.n == 0x1380ull + v.w(8)) {          // its fonts: letter sizes, then one sheet
            u32 s = v.w(8);
            if (s == 0x10000) emit(256, 128, RGBA4, v.from(0x1380));
            else if (s == 0x40000) emit(512, 256, RGBA4, v.from(0x1380));
            else if (s == 0x80000) emit(512, 512, RGBA4, v.from(0x1380));
            return true;
        }
        if (v.n < 10 || (v.h(0) != 0 && v.h(0) != 0xFFFF) || v.w(6)) return false;
        u64 w = v.h(2), h = v.h(4), n = v.n - 10;
        if (w < 8 || h < 8 || w > 1024 || h > 1024 || (w & (w - 1)) || (h & (h - 1)) || (n != w * h * 2 && n != w * h)) return false;
        emit((int)w, (int)h, n == w * h ? ETC1A4 : v.h(0) ? RGBA4 : RGB5A1, v.from(10));
        return true;
    }

    /** Many games keep zlib streams inside archives of their own, at any position. */
    void streams(const View &v, int depth) {
        std::vector<u8> o;
        for (u64 at = 0; at + 16 < v.n && !stop;) {
            auto *q = (const u8 *)memchr(v.p + at, 0x78, (size_t)(v.n - at - 16));
            if (!q) return;
            at = q - v.p;
            u8 level = q[1];
            u64 used = level == 0x9C || level == 0xDA || level == 0x01 || level == 0x5E ? inflate(v, at, o) : 0;
            if (used && !menu({o.data(), o.size()})) scan({o.data(), o.size()}, depth + 1);
            at += used ? used : 1;
        }
    }

    void scan(const View &v, int depth = 0) {
        if (stop || v.n < 0x40) return;
        if (unpack(v, depth)) return;
        if (depth < 7) {
            if (v.is(0, "CRAG")) return garc(v, depth);
            if (v.is(0, "SARC")) return sarc(v, depth);
        }
        // Most archives keep their files uncompressed and aligned, so look for known headers.
        for (u64 o = 0; o + 0x28 <= v.n && !stop; o += 4) {
            u32 m;
            memcpy(&m, v.p + o, 4);
            switch (m) {
            case 0x4B505443: ctpk(v.from(o)); break;                        // CTPK
            case 0x62787463: texChunk(v.from(o), v.w(o + 0x10), v.w(o + 0x14)); break; // ctxb
            case 0x20626D63: cmb(v.from(o)); break;                         // "cmb "
            case 0x424F5854: txob(v, o); break;                             // TXOB
            case 0x00484342: bch(v.from(o)); break;                         // BCH
            case 0x4D494C43: layoutImage(v, o, false); break;               // CLIM
            case 0x4D494C46: layoutImage(v, o, true); break;                // FLIM
            case 0x43474D49: if (v.w(o + 4) == 0x3030) imgc(v.from(o)); break; // IMGC
            case 0x0938A2E5:                                                // Ben 10: full-screen pictures
                if (v.w(o + 4) == 1) emit((int)v.w(o + 8), (int)v.w(o + 12), RGB5A1, v.from(o + 128));
                break;
            case 0x15041213: if (v.is(o + 8, "texture")) gameFreak(v.from(o)); break;
            case 0x307A6159: case 0x01537A4C: if (o) unpack(v.from(o), depth); break;  // nested Yaz0, LzS
            case 0x544E4643: case 0x544E4646: font(v.from(o)); break;       // CFNT, FFNT
            }
        }
        if (depth < 3) streams(v, depth);
    }
};
} // namespace

TX_API int tx_info(const char *path, TxInfo *out) {
    memset(out, 0, sizeof *out);
    Rom rom(path);
    Block head, icon;
    u64 at = 0;
    if (int e = findNcch(rom, at, head)) return e;
    snprintf(out->id, sizeof out->id, "%016llX", (unsigned long long)head.v.d(0x118));
    if (int e = smdh(rom, at, head.v, icon)) return e;
    const View &s = icon.v;
    if (s.p) {
        std::string name;
        for (int lang : {1, 0, 2, 3, 4, 5}) if ((name = utf8(s, 8 + lang * 0x200ull, 0x40)).size()) break;
        snprintf(out->name, sizeof out->name, "%s", name.c_str());
        View i = s.sub(0x24C0, 48 * 48 * 2);
        if (i.p) {
            std::vector<u8> px;
            decode(i.p, 48, 48, RGB565, px);
            memcpy(out->icon, px.data(), px.size());
            out->hasIcon = 1;
        }
    }
    return 0;
}

TX_API int tx_extract(const char *path, TxTexture texture, TxProgress progress, void *user) {
    Rom rom(path);
    Block head, b, tab;
    u64 at = 0;
    if (int e = findNcch(rom, at, head)) return e;
    u64 fs = at + (u64)head.v.w(0x1B0) * 0x200, len = (u64)head.v.w(0x1B4) * 0x200;
    if (int e = rom.get(fs, std::min<u64>(len, 0x60), b)) return e;
    if (len < 0x60 || !b.v.p || fs > rom.size || len > rom.size - fs) return ERR_DAMAGED;
    if (!b.v.is(0, "IVFC")) return ERR_ENCRYPTED;
    u64 l3 = up(0x60 + (u64)b.v.w(8), 1ull << (b.v.w(0x4C) & 31));
    if (l3 + 0x28 > len) return ERR_DAMAGED;
    if (int e = rom.get(fs + l3, 0x28, b)) return e;
    if (b.v.w(0) != 0x28) return ERR_DAMAGED;
    u64 metaAt = l3 + b.v.w(0x1C), metaLen = b.v.w(0x20), data = l3 + b.v.w(0x24);
    if (metaAt + metaLen > len || data > len || metaLen > 256u << 20) return ERR_DAMAGED;
    if (int e = rom.get(fs + metaAt, metaLen, tab)) return e;
    const View &meta = tab.v;
    if (!meta.p) return ERR_DAMAGED;

    Finder f{texture, progress, user};
    u64 total = 1, done = 0;
    for (int pass = 0; pass < 2; pass++)
        for (u64 o = 0; o + 0x20 <= meta.n && !f.stop; o += 0x20 + up(meta.w(o + 0x1C), 4)) {
            u64 a = meta.d(o + 8), size = meta.d(o + 0x10);
            if (!pass) { total += size; continue; }
            if (size && a <= len - data && size <= len - data - a) {
                if (int e = rom.get(fs + data + a, size, b)) return e;
                f.scan(b.v);
            }
            done += size;
            if (!progress(user, (int)(done * 100 / total), f.found)) f.stop = true;
        }
    return f.stop ? ERR_STOPPED : 0;
}

TX_API const char *tx_error(int code) {
    switch (code) {
    case ERR_OPEN: return "The game file could not be opened.";
    case ERR_TYPE: return "Textures can only be taken straight from 3DS games (.3ds, .cci, .cxi, .cia, .app, .zcci, .zcxi, .zcia).";
    case ERR_ENCRYPTED: return "This game file is encrypted. Use a decrypted copy.";
    case ERR_SPACE: return "There is not enough free storage to unpack this game.";
    case ERR_STOPPED: return "Stopped.";
    default: return "This game file is damaged or not supported.";
    }
}
