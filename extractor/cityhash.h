// CityHash64, Copyright (c) 2011 Google, Inc. MIT licence, see cityhash.cpp
#pragma once
#include <cstddef>
#include <cstdint>
#include <utility>
namespace Common {
typedef std::pair<uint64_t, uint64_t> uint128;
inline uint64_t Hash128to64(const uint128& x) {
    const uint64_t k = 0x9ddfea08eb382d69ULL;
    uint64_t a = (x.first ^ x.second) * k;
    a ^= a >> 47;
    uint64_t b = (x.second ^ a) * k;
    b ^= b >> 47;
    return b * k;
}
inline uint64_t swap64(uint64_t v) {
    v = (v & 0x00FF00FF00FF00FFULL) << 8 | (v >> 8 & 0x00FF00FF00FF00FFULL);
    v = (v & 0x0000FFFF0000FFFFULL) << 16 | (v >> 16 & 0x0000FFFF0000FFFFULL);
    return v << 32 | v >> 32;
}
uint64_t CityHash64(const char* s, std::size_t len);
}
