# Makefile for Tiger eBPF traffic monitor program
#
# Prerequisites:
#   - clang (with BPF target support)
#   - linux-headers (for BPF helper definitions)
#   - bpf/bpf_helpers.h (from libbpf or kernel source)
#
# Usage:
#   make              # Build for arm64 (default)
#   make ARCH=x86_64  # Build for x86_64 (testing)
#   make clean        # Remove build artifacts
#   make install      # Copy to device via adb

CLANG ?= clang
LLC ?= llc
ARCH ?= arm64

# BPF target triple
ifeq ($(ARCH),arm64)
  TARGET = bpf
  CFLAGS_ARCH = -D__TARGET_ARCH_arm64
else ifeq ($(ARCH),x86_64)
  TARGET = bpf
  CFLAGS_ARCH = -D__TARGET_ARCH_x86
endif

# Include paths — adjust to your NDK/kernel headers location
INCLUDES = -I./include \
           -I/usr/include \
           -I/usr/include/bpf

CFLAGS = -target $(TARGET) \
         -O2 \
         -g \
         -Wall \
         -Werror \
         $(CFLAGS_ARCH) \
         $(INCLUDES) \
         -D__BPF_TRACING__

OUTPUT_DIR = build
INSTALL_PATH = /data/adb/tiger/ebpf

.PHONY: all clean install

all: $(OUTPUT_DIR)/traffic_monitor.o

$(OUTPUT_DIR)/traffic_monitor.o: traffic_monitor.c | $(OUTPUT_DIR)
	$(CLANG) $(CFLAGS) -c $< -o $@

$(OUTPUT_DIR):
	mkdir -p $(OUTPUT_DIR)

clean:
	rm -rf $(OUTPUT_DIR)

install: $(OUTPUT_DIR)/traffic_monitor.o
	adb push $(OUTPUT_DIR)/traffic_monitor.o $(INSTALL_PATH)/traffic_monitor.o
	adb shell chmod 644 $(INSTALL_PATH)/traffic_monitor.o
