/* SPDX-License-Identifier: (LGPL-2.1 OR BSD-2-Clause) */
/**
 * Minimal BPF endian helpers for Tiger eBPF programs.
 */
#ifndef __BPF_ENDIAN_H
#define __BPF_ENDIAN_H

#include <linux/types.h>

/* BPF programs run in the kernel's native endianness.
 * Network byte order is big-endian; we need conversion helpers. */

#if __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__

static __always_inline __u16 bpf_htons(__u16 val)
{
    return __builtin_bswap16(val);
}

static __always_inline __u16 bpf_ntohs(__u16 val)
{
    return __builtin_bswap16(val);
}

static __always_inline __u32 bpf_htonl(__u32 val)
{
    return __builtin_bswap32(val);
}

static __always_inline __u32 bpf_ntohl(__u32 val)
{
    return __builtin_bswap32(val);
}

#elif __BYTE_ORDER__ == __ORDER_BIG_ENDIAN__

#define bpf_htons(x) (x)
#define bpf_ntohs(x) (x)
#define bpf_htonl(x) (x)
#define bpf_ntohl(x) (x)

#else
#error "Unsupported byte order"
#endif

#ifndef __always_inline
#define __always_inline inline __attribute__((always_inline))
#endif

#endif /* __BPF_ENDIAN_H */
