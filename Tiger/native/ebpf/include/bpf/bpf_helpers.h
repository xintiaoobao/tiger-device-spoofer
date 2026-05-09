/* SPDX-License-Identifier: (LGPL-2.1 OR BSD-2-Clause) */
/**
 * Minimal BPF helper definitions for Tiger eBPF programs.
 * Based on libbpf's bpf_helpers.h — provides macros and helper declarations
 * needed to compile BPF programs with clang.
 */
#ifndef __BPF_HELPERS_H
#define __BPF_HELPERS_H

#include <linux/bpf.h>

/* Section attribute for BPF programs and maps */
#define SEC(name) __attribute__((section(name), used))

/* Map definition helpers */
#define __uint(name, val) int (*name)[val]
#define __type(name, val) typeof(val) *name
#define __array(name, val) typeof(val) *name[]

/* BPF helper function declarations */
static void *(*bpf_map_lookup_elem)(void *map, const void *key) =
    (void *)BPF_FUNC_map_lookup_elem;

static long (*bpf_map_update_elem)(void *map, const void *key,
    const void *value, __u64 flags) =
    (void *)BPF_FUNC_map_update_elem;

static long (*bpf_map_delete_elem)(void *map, const void *key) =
    (void *)BPF_FUNC_map_delete_elem;

static __u32 (*bpf_get_socket_uid)(void *ctx) =
    (void *)BPF_FUNC_get_socket_uid;

static __u64 (*bpf_ktime_get_ns)(void) =
    (void *)BPF_FUNC_ktime_get_ns;

static long (*bpf_trace_printk)(const char *fmt, __u32 fmt_size, ...) =
    (void *)BPF_FUNC_trace_printk;

/* Flags for bpf_map_update_elem */
#ifndef BPF_NOEXIST
#define BPF_NOEXIST 1
#endif

#ifndef BPF_EXIST
#define BPF_EXIST 2
#endif

#ifndef BPF_ANY
#define BPF_ANY 0
#endif

/* Always inline hint for BPF verifier */
#ifndef __always_inline
#define __always_inline inline __attribute__((always_inline))
#endif

#endif /* __BPF_HELPERS_H */
