# SPDX-License-Identifier: GPL-3.0-or-later
PKG_CONFIG ?= pkg-config
PROTOCOLS ?= $(shell $(PKG_CONFIG) --variable=pkgdatadir wayland-protocols)
OUT ?= .
PACKAGES = xkbcommon wayland-client libdrm gstreamer-app-1.0 gstreamer-video-1.0 gstreamer-allocators-1.0 json-c
XML = $(PROTOCOLS)/stable/xdg-shell/xdg-shell.xml $(PROTOCOLS)/stable/linux-dmabuf/linux-dmabuf-v1.xml $(PROTOCOLS)/staging/linux-drm-syncobj/linux-drm-syncobj-v1.xml $(PROTOCOLS)/unstable/text-input/text-input-unstable-v3.xml
NAMES = $(basename $(notdir $(XML)))
all: $(OUT)/xr-synapse-window
define protocol
$(OUT)/$(basename $(notdir $(1))).h: $(1)
	mkdir -p $(OUT)
	wayland-scanner client-header $$< $$@
$(OUT)/$(basename $(notdir $(1))).c: $(1)
	mkdir -p $(OUT)
	wayland-scanner private-code $$< $$@
endef
$(foreach x,$(XML),$(eval $(call protocol,$(x))))
$(OUT)/xr-synapse-window: window.c toolbar.h $(addprefix $(OUT)/,$(addsuffix .h,$(NAMES)) $(addsuffix .c,$(NAMES)))
	$(CC) -std=gnu11 -O2 -Wall -Wextra -Werror -Wno-unused-parameter $(CFLAGS) -I$(OUT) $(shell $(PKG_CONFIG) --cflags $(PACKAGES)) window.c $(addprefix $(OUT)/,$(addsuffix .c,$(NAMES))) $(LDFLAGS) $(shell $(PKG_CONFIG) --libs $(PACKAGES)) -o $@
