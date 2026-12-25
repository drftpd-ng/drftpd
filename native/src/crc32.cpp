/*
 * This file is part of DrFTPD, Distributed FTP Daemon.
 *
 * DrFTPD is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * DrFTPD is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with DrFTPD; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */
#include "crc32.h"

#include <zlib.h>

#if defined(__x86_64__)
#include <immintrin.h>
#elif defined(__aarch64__)
#include <arm_acle.h>
#include <cstring>
#ifdef __linux__
#include <asm/hwcap.h>
#include <sys/auxv.h>
#endif
#endif

namespace drftpd {

static uint32_t crc32Zlib(uint32_t crc, const void *data, size_t length) {
    return uint32_t(crc32_z(crc, static_cast<const Bytef *>(data), length));
}

#if defined(__x86_64__)

/**
 * Folds 64 bytes at a time with carry-less multiplication, then reduces: "Fast CRC Computation for Generic Polynomials
 * Using PCLMULQDQ Instruction" (Intel, 2009), with its constants for the reflected polynomial 0xEDB88320.
 * length is a multiple of 16, at least 64. crc is the inverted value.
 */
__attribute__((target("pclmul,sse4.1")))
static uint32_t foldPclmul(uint32_t crc, const uint8_t *p, size_t length) {
    const __m128i k1k2 = _mm_set_epi64x(0x01c6e41596, 0x0154442bd4);
    const __m128i k3k4 = _mm_set_epi64x(0x00ccaa009e, 0x01751997d0);
    const __m128i k5 = _mm_set_epi64x(0, 0x0163cd6124);
    const __m128i poly = _mm_set_epi64x(0x01f7011641, 0x01db710641);
    auto load = [](const uint8_t *at) __attribute__((target("pclmul,sse4.1"))) {
        return _mm_loadu_si128(reinterpret_cast<const __m128i *>(at));
    };
    auto fold = [](__m128i x, __m128i k, __m128i next) __attribute__((target("pclmul,sse4.1"))) {
        return _mm_xor_si128(_mm_xor_si128(_mm_clmulepi64_si128(x, k, 0x00), _mm_clmulepi64_si128(x, k, 0x11)), next);
    };
    __m128i x1 = _mm_xor_si128(load(p), _mm_cvtsi32_si128(int(crc)));
    __m128i x2 = load(p + 16), x3 = load(p + 32), x4 = load(p + 48);
    p += 64;
    length -= 64;
    for (; length >= 64; p += 64, length -= 64) {
        x1 = fold(x1, k1k2, load(p));
        x2 = fold(x2, k1k2, load(p + 16));
        x3 = fold(x3, k1k2, load(p + 32));
        x4 = fold(x4, k1k2, load(p + 48));
    }
    x1 = fold(x1, k3k4, x2);
    x1 = fold(x1, k3k4, x3);
    x1 = fold(x1, k3k4, x4);
    for (; length >= 16; p += 16, length -= 16) {
        x1 = fold(x1, k3k4, load(p));
    }
    // 128 bits to 64, then Barrett reduction to 32
    const __m128i mask = _mm_setr_epi32(~0, 0, ~0, 0);
    x2 = _mm_clmulepi64_si128(x1, k3k4, 0x10);
    x1 = _mm_xor_si128(_mm_srli_si128(x1, 8), x2);
    x2 = _mm_srli_si128(x1, 4);
    x1 = _mm_xor_si128(_mm_clmulepi64_si128(_mm_and_si128(x1, mask), k5, 0x00), x2);
    x2 = _mm_clmulepi64_si128(_mm_and_si128(x1, mask), poly, 0x10);
    x2 = _mm_clmulepi64_si128(_mm_and_si128(x2, mask), poly, 0x00);
    return uint32_t(_mm_extract_epi32(_mm_xor_si128(x1, x2), 1));
}

static uint32_t crc32Pclmul(uint32_t crc, const void *data, size_t length) {
    auto p = static_cast<const uint8_t *>(data);
    if (length >= 64) {
        size_t folded = length & ~size_t(15);
        crc = ~foldPclmul(~crc, p, folded);
        p += folded;
        length -= folded;
    }
    return length ? crc32Zlib(crc, p, length) : crc;
}

static bool hasPclmul() {
    return __builtin_cpu_supports("pclmul") && __builtin_cpu_supports("sse4.1");
}

static const bool useHardware = hasPclmul();
static constexpr const char *HARDWARE = "pclmul";
#define crc32Hardware crc32Pclmul

#elif defined(__aarch64__)

#ifdef __clang__
__attribute__((target("crc")))
#else
__attribute__((target("+crc")))
#endif
static uint32_t crc32Armv8(uint32_t crc, const void *data, size_t length) {
    auto p = static_cast<const uint8_t *>(data);
    crc = ~crc;
    for (; length >= 8; p += 8, length -= 8) {
        uint64_t v;
        memcpy(&v, p, 8);
        crc = __crc32d(crc, v);
    }
    for (; length; p++, length--) {
        crc = __crc32b(crc, *p);
    }
    return ~crc;
}

static bool hasCrc() {
#ifdef __linux__
    return getauxval(AT_HWCAP) & HWCAP_CRC32;
#else
    return true; // every 64-bit Mac
#endif
}

static const bool useHardware = hasCrc();
static constexpr const char *HARDWARE = "armv8";
#define crc32Hardware crc32Armv8

#else

static constexpr bool useHardware = false;
static constexpr const char *HARDWARE = "zlib";
#define crc32Hardware crc32Zlib

#endif

uint32_t crc32(uint32_t crc, const void *data, size_t length) {
    return useHardware ? crc32Hardware(crc, data, length) : crc32Zlib(crc, data, length);
}

const char *crc32Implementation() {
    return useHardware ? HARDWARE : "zlib";
}

} // namespace drftpd
