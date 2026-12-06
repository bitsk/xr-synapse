// SPDX-License-Identifier: GPL-3.0-or-later
// A Wayland window owns one encoded Android display. Decoder buffers remain
// in the capture pool until the compositor signals their release timeline.
#define _GNU_SOURCE
#include "linux-dmabuf-v1.h"
#include "linux-drm-syncobj-v1.h"
#include "text-input-unstable-v3.h"
#include "xdg-shell.h"
#include <drm_fourcc.h>
#include <errno.h>
#include <fcntl.h>
#include <gst/allocators/gstdmabuf.h>
#include <gst/app/gstappsink.h>
#include <gst/video/video-info-dma.h>
#include <gst/video/video.h>
#include <json-c/json.h>
#include <linux/input-event-codes.h>
#include <poll.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <xf86drm.h>
#include <xkbcommon/xkbcommon.h>

struct window {
  struct wl_display *display;
  struct wl_compositor *compositor;
  struct wl_surface *surface;
  struct wl_shm *shm;
  struct wl_subcompositor *subcompositor;
  struct wl_surface *bar;
  struct wl_subsurface *bar_role;
  struct wl_buffer *bar_buffer;
  bool over_bar, rotated;
  int bar_press;
  struct wl_seat *seat;
  struct wl_pointer *pointer;
  struct wl_keyboard *keyboard;
  struct xkb_state *key_state;
  bool keyboard_focus, held[KEY_MAX + 1];
  struct xdg_wm_base *wm;
  struct zwp_text_input_manager_v3 *input_manager;
  struct zwp_text_input_v3 *input;
  struct zwp_linux_dmabuf_v1 *buffers;
  struct wp_linux_drm_syncobj_manager_v1 *sync_manager;
  struct wp_linux_drm_syncobj_surface_v1 *sync;
  GList *leases;
  dev_t device;
  bool configured, closing, nv12, down, pointed, text_focus;
  double x, y;
  int drm, wake;
  unsigned width, height, submitted, released;
};
#include "toolbar.h"

static void wake_main(struct window *w) {
  uint64_t one = 1;
  if (write(w->wake, &one, sizeof one) < 0 && errno != EAGAIN)
    perror("decoder wake");
}
static GstFlowReturn sample_ready(GstAppSink *sink, gpointer data) {
  wake_main(data);
  return GST_FLOW_OK;
}
static GstBusSyncReply bus_event(GstBus *bus, GstMessage *msg, gpointer data) {
  if (GST_MESSAGE_TYPE(msg) == GST_MESSAGE_ERROR ||
      GST_MESSAGE_TYPE(msg) == GST_MESSAGE_EOS)
    wake_main(data);
  return GST_BUS_PASS;
}
static gboolean allocation(GstAppSink *sink, GstQuery *query, gpointer unused) {
  gst_query_add_allocation_meta(query, GST_VIDEO_META_API_TYPE, NULL);
  return TRUE;
}
static void ping(void *d, struct xdg_wm_base *wm, uint32_t serial) {
  xdg_wm_base_pong(wm, serial);
}
static const struct xdg_wm_base_listener wm_events = {.ping = ping};
static void configure(void *d, struct xdg_surface *s, uint32_t serial) {
  xdg_surface_ack_configure(s, serial);
  ((struct window *)d)->configured = true;
}
static const struct xdg_surface_listener surface_events = {.configure =
                                                               configure};
static void resized(void *d, struct xdg_toplevel *t, int32_t w, int32_t h,
                    struct wl_array *states) {}
static void closed(void *d, struct xdg_toplevel *t) {
  ((struct window *)d)->closing = true;
}
static const struct xdg_toplevel_listener top_events = {.configure = resized,
                                                        .close = closed};

static void pointer_event(struct window *w, const char *event, double scroll) {
  if (!w->pointed || !w->width || !w->height)
    return;
  int x=CLAMP((int)(w->rotated ? w->width-1-w->y : w->x),0,(int)w->width-1),
      y=CLAMP((int)(w->rotated ? w->x : w->y),0,(int)w->height-1);
  printf("{\"op\":\"%s\",\"x\":%d,\"y\":%d,\"width\":%u,\"height\":%u,\"scroll\":%.4f}\n",
         event, x, y, w->width, w->height, scroll);
  fflush(stdout);
}
static void enter(void *d, struct wl_pointer *p, uint32_t serial,
                  struct wl_surface *s, wl_fixed_t x, wl_fixed_t y) {
  struct window *w = d;
  w->over_bar = (w->bar && s==w->bar);
  w->pointed = (s == w->surface);
  w->x = wl_fixed_to_double(x);
  w->y = wl_fixed_to_double(y);
}
static void leave(void *d, struct wl_pointer *p, uint32_t serial,
                  struct wl_surface *s) {
  struct window *w = d;
  if (w->down)
    pointer_event(w, "up", 0);
  w->pointed = false;
  w->over_bar=false;
  w->bar_press=-1;
  w->down = false;
}
static void motion(void *d, struct wl_pointer *p, uint32_t time, wl_fixed_t x,
                   wl_fixed_t y) {
  struct window *w = d;
  w->x = wl_fixed_to_double(x);
  w->y = wl_fixed_to_double(y);
  if (w->down)
    pointer_event(w, "move", 0);
}
static void button(void *d, struct wl_pointer *p, uint32_t serial,
                   uint32_t time, uint32_t key, uint32_t state) {
  struct window *w = d;
  if (key==BTN_LEFT && w->over_bar) {bar_button(w,state); return;}
  if (key != BTN_LEFT || !w->pointed)
    return;
  w->down = state == WL_POINTER_BUTTON_STATE_PRESSED;
  pointer_event(w, w->down ? "down" : "up", 0);
}
static void axis(void *d, struct wl_pointer *p, uint32_t time, uint32_t axis,
                 wl_fixed_t v) {
  if (axis == WL_POINTER_AXIS_VERTICAL_SCROLL)
    pointer_event(d, "scroll", -wl_fixed_to_double(v) / 10.);
}
static const struct wl_pointer_listener pointer_events = {.enter = enter,
                                                          .leave = leave,
                                                          .motion = motion,
                                                          .button = button,
                                                          .axis = axis};
// wl_keyboard sends evdev codes. Android's independent display accepts
// KeyEvent codes and an explicit meta state, including already latched Caps.
static const uint16_t android_codes[KEY_MAX + 1] = {
    [KEY_ESC] = 111,      [KEY_TAB] = 61,        [KEY_BACKSPACE] = 67,
    [KEY_ENTER] = 66,     [KEY_SPACE] = 62,      [KEY_LEFT] = 21,
    [KEY_RIGHT] = 22,     [KEY_UP] = 19,         [KEY_DOWN] = 20,
    [KEY_DELETE] = 112,   [KEY_HOME] = 122,      [KEY_END] = 123,
    [KEY_LEFTSHIFT] = 59, [KEY_RIGHTSHIFT] = 60, [KEY_CAPSLOCK] = 115,
    [KEY_LEFTCTRL] = 113, [KEY_RIGHTCTRL] = 114, [KEY_LEFTALT] = 57,
    [KEY_RIGHTALT] = 58,  [KEY_GRAVE] = 68,      [KEY_MINUS] = 69,
    [KEY_EQUAL] = 70,     [KEY_LEFTBRACE] = 71,  [KEY_RIGHTBRACE] = 72,
    [KEY_BACKSLASH] = 73, [KEY_SEMICOLON] = 74,  [KEY_APOSTROPHE] = 75,
    [KEY_SLASH] = 76,     [KEY_COMMA] = 55,      [KEY_DOT] = 56,
    [KEY_0] = 7,          [KEY_1] = 8,           [KEY_2] = 9,
    [KEY_3] = 10,         [KEY_4] = 11,          [KEY_5] = 12,
    [KEY_6] = 13,         [KEY_7] = 14,          [KEY_8] = 15,
    [KEY_9] = 16,         [KEY_A] = 29,          [KEY_B] = 30,
    [KEY_C] = 31,         [KEY_D] = 32,          [KEY_E] = 33,
    [KEY_F] = 34,         [KEY_G] = 35,          [KEY_H] = 36,
    [KEY_I] = 37,         [KEY_J] = 38,          [KEY_K] = 39,
    [KEY_L] = 40,         [KEY_M] = 41,          [KEY_N] = 42,
    [KEY_O] = 43,         [KEY_P] = 44,          [KEY_Q] = 45,
    [KEY_R] = 46,         [KEY_S] = 47,          [KEY_T] = 48,
    [KEY_U] = 49,         [KEY_V] = 50,          [KEY_W] = 51,
    [KEY_X] = 52,         [KEY_Y] = 53,          [KEY_Z] = 54,
};
static void keymap(void *data, struct wl_keyboard *kbd, uint32_t format, int fd,
                   uint32_t size) {
  struct window *w = data;
  struct xkb_context *ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
  struct xkb_keymap *map = NULL;
  if (ctx && format == WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1 && size) {
    char *bytes = mmap(NULL, size, PROT_READ, MAP_PRIVATE, fd, 0);
    if (bytes != MAP_FAILED) {
      map = xkb_keymap_new_from_buffer(ctx, bytes, size - 1,
                                       XKB_KEYMAP_FORMAT_TEXT_V1,
                                       XKB_KEYMAP_COMPILE_NO_FLAGS);
      munmap(bytes, size);
    }
  }
  close(fd);
  xkb_state_unref(w->key_state);
  w->key_state = map ? xkb_state_new(map) : NULL;
  xkb_keymap_unref(map);
  xkb_context_unref(ctx);
  if (!w->key_state) {
    fputs("Invalid Wayland keyboard keymap\n", stderr);
    w->closing = true;
  }
}
static void key_enter(void *data, struct wl_keyboard *kbd, uint32_t serial,
                      struct wl_surface *surface, struct wl_array *keys) {
  struct window *w = data;
  w->keyboard_focus = surface == w->surface;
}
static void emit_key(struct window *w, uint32_t key, bool down) {
  unsigned meta = 0;
  if (xkb_state_mod_name_is_active(w->key_state, XKB_MOD_NAME_SHIFT,
                                   XKB_STATE_MODS_EFFECTIVE) > 0)
    meta |= 1;
  if (xkb_state_mod_name_is_active(w->key_state, XKB_MOD_NAME_ALT,
                                   XKB_STATE_MODS_EFFECTIVE) > 0)
    meta |= 2;
  if (xkb_state_mod_name_is_active(w->key_state, XKB_MOD_NAME_CTRL,
                                   XKB_STATE_MODS_EFFECTIVE) > 0)
    meta |= 0x1000;
  if (xkb_state_mod_name_is_active(w->key_state, XKB_MOD_NAME_CAPS,
                                   XKB_STATE_MODS_LOCKED) > 0)
    meta |= 0x100000;
  printf("{\"op\":\"key\",\"code\":%u,\"down\":%s,\"meta\":%u}\n",
         android_codes[key], down ? "true" : "false", meta);
  fflush(stdout);
  w->held[key] = down;
}
static void key_leave(void *data, struct wl_keyboard *kbd, uint32_t serial,
                      struct wl_surface *surface) {
  struct window *w = data;
  for (unsigned key = 0; key <= KEY_MAX; key++)
    if (w->held[key] && w->key_state)
      emit_key(w, key, false);
  w->keyboard_focus = false;
}
static void key_event(void *data, struct wl_keyboard *kbd, uint32_t serial,
                      uint32_t time, uint32_t key, uint32_t state) {
  struct window *w = data;
  if (w->keyboard_focus && w->key_state && key <= KEY_MAX && android_codes[key])
    emit_key(w, key, state == WL_KEYBOARD_KEY_STATE_PRESSED);
}
static void key_modifiers(void *data, struct wl_keyboard *kbd, uint32_t serial,
                          uint32_t down, uint32_t latched, uint32_t locked,
                          uint32_t group) {
  struct window *w = data;
  if (w->key_state)
    xkb_state_update_mask(w->key_state, down, latched, locked, 0, 0, group);
}
static const struct wl_keyboard_listener key_events = {.keymap = keymap,
                                                       .enter = key_enter,
                                                       .leave = key_leave,
                                                       .key = key_event,
                                                       .modifiers =
                                                           key_modifiers};
static void capabilities(void *d, struct wl_seat *seat, uint32_t caps) {
  struct window *w = d;
  if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && !w->keyboard) {
    w->keyboard = wl_seat_get_keyboard(seat);
    wl_keyboard_add_listener(w->keyboard, &key_events, w);
  } else if (!(caps & WL_SEAT_CAPABILITY_KEYBOARD) && w->keyboard) {
    key_leave(w, w->keyboard, 0, w->surface);
    wl_keyboard_destroy(w->keyboard);
    w->keyboard = NULL;
  }
  if ((caps & WL_SEAT_CAPABILITY_POINTER) && !w->pointer) {
    w->pointer = wl_seat_get_pointer(seat);
    wl_pointer_add_listener(w->pointer, &pointer_events, w);
  } else if (!(caps & WL_SEAT_CAPABILITY_POINTER) && w->pointer) {
    leave(w, w->pointer, 0, w->surface);
    wl_pointer_destroy(w->pointer);
    w->pointer = NULL;
  }
}
static const struct wl_seat_listener seat_events = {.capabilities =
                                                        capabilities};
static void text_enter(void *d, struct zwp_text_input_v3 *input,
                       struct wl_surface *surface) {
  struct window *w = d;
  if (surface != w->surface)
    return;
  w->text_focus = true;
  zwp_text_input_v3_enable(input);
  zwp_text_input_v3_commit(input);
}
static void text_leave(void *d, struct zwp_text_input_v3 *input,
                       struct wl_surface *surface) {
  ((struct window *)d)->text_focus = false;
}
static void preedit(void *d, struct zwp_text_input_v3 *i, const char *s,
                    int32_t begin, int32_t end) {}
static void commit_text(void *d, struct zwp_text_input_v3 *i, const char *s) {
  if (!((struct window *)d)->text_focus || !s || !*s || strlen(s) > 4096)
    return;
  struct json_object *text = json_object_new_string(s);
  printf("{\"op\":\"text\",\"value\":%s}\n", json_object_to_json_string(text));
  fflush(stdout);
  json_object_put(text);
}
static void delete_text(void *d, struct zwp_text_input_v3 *i, uint32_t before,
                        uint32_t after) {}
static void done_text(void *d, struct zwp_text_input_v3 *i, uint32_t serial) {}
static const struct zwp_text_input_v3_listener ime_events = {
    .enter = text_enter,
    .leave = text_leave,
    .preedit_string = preedit,
    .commit_string = commit_text,
    .delete_surrounding_text = delete_text,
    .done = done_text};
static void main_device(void *d, struct zwp_linux_dmabuf_feedback_v1 *f,
                        struct wl_array *v) {
  if (v->size == sizeof(dev_t))
    memcpy(&((struct window *)d)->device, v->data, v->size);
}
static void formats(void *d, struct zwp_linux_dmabuf_feedback_v1 *f, int fd,
                    uint32_t len) {
  struct entry {
    uint32_t fourcc, pad;
    uint64_t modifier;
  };
  struct entry *table = mmap(NULL, len, PROT_READ, MAP_PRIVATE, fd, 0);
  close(fd);
  if (table == MAP_FAILED)
    return;
  for (unsigned i = 0; i < len / sizeof(*table); i++)
    if (table[i].fourcc == DRM_FORMAT_NV12 &&
        table[i].modifier == DRM_FORMAT_MOD_LINEAR)
      ((struct window *)d)->nv12 = true;
  munmap(table, len);
}
static void feedback_done(void *d, struct zwp_linux_dmabuf_feedback_v1 *f) {}
static void tranche_array(void *d, struct zwp_linux_dmabuf_feedback_v1 *f,
                          struct wl_array *a) {}
static void tranche_flags(void *d, struct zwp_linux_dmabuf_feedback_v1 *f,
                          uint32_t flags) {}
static const struct zwp_linux_dmabuf_feedback_v1_listener feedback_events = {
    .main_device = main_device,
    .format_table = formats,
    .done = feedback_done,
    .tranche_done = feedback_done,
    .tranche_target_device = tranche_array,
    .tranche_formats = tranche_array,
    .tranche_flags = tranche_flags};
static void global(void *d, struct wl_registry *r, uint32_t id,
                   const char *name, uint32_t version) {
  struct window *w = d;
#define BIND(member, iface, ver)                                               \
  if (!strcmp(name, #iface) && version >= ver)                                 \
  w->member = wl_registry_bind(r, id, &iface##_interface, ver)
  BIND(compositor, wl_compositor, 4);
  BIND(shm,wl_shm,1);
  BIND(subcompositor,wl_subcompositor,1);
  BIND(wm, xdg_wm_base, 1);
  BIND(buffers, zwp_linux_dmabuf_v1, 4);
  BIND(sync_manager, wp_linux_drm_syncobj_manager_v1, 1);
  BIND(input_manager, zwp_text_input_manager_v3, 1);
  BIND(seat, wl_seat, 1);
#undef BIND
}
static void removed(void *d, struct wl_registry *r, uint32_t id) {}
static const struct wl_registry_listener registry_events = {global, removed};

struct lease {
  GstSample *sample;
  struct wl_buffer *buffer;
  uint32_t timeline;
};

/* linux-drm-syncobj makes the release timeline authoritative. wl_buffer.release
 * alone need not be sent and does not authorize reusing an explicit-sync
 * buffer. */
static bool retire_buffers(struct window *w, bool decoder_stopped) {
  for (GList *node = w->leases, *next; node; node = next) {
    struct lease *lease = node->data;
    uint64_t point = 0;
    next = node->next;
    if (!decoder_stopped) {
      if (drmSyncobjQuery(w->drm, &lease->timeline, &point, 1))
        return false;
      if (point < 2)
        continue;
      w->released++;
    }
    drmSyncobjDestroy(w->drm, lease->timeline);
    wl_buffer_destroy(lease->buffer);
    gst_sample_unref(lease->sample);
    g_free(lease);
    w->leases = g_list_delete_link(w->leases, node);
  }
  return true;
}
static bool submit(struct window *w, GstSample *sample) {
  GstVideoInfoDmaDrm info;
  gst_video_info_dma_drm_init(&info);
  GstBuffer *b = gst_sample_get_buffer(sample);
  GstVideoMeta *m = gst_buffer_get_video_meta(b);
  if (!m ||
      !gst_video_info_dma_drm_from_caps(&info, gst_sample_get_caps(sample)) ||
      info.drm_fourcc != DRM_FORMAT_NV12 ||
      info.drm_modifier != DRM_FORMAT_MOD_LINEAR || m->n_planes != 2 ||
      (m->width | m->height) & 1 || m->width != (unsigned)info.vinfo.width ||
      m->height != (unsigned)info.vinfo.height ||
      info.vinfo.colorimetry.matrix != GST_VIDEO_COLOR_MATRIX_BT709 ||
      info.vinfo.colorimetry.range != GST_VIDEO_COLOR_RANGE_16_235 ||
      info.vinfo.colorimetry.transfer != GST_VIDEO_TRANSFER_BT709 ||
      info.vinfo.colorimetry.primaries != GST_VIDEO_COLOR_PRIMARIES_BT709 ||
      (info.vinfo.chroma_site != GST_VIDEO_CHROMA_SITE_MPEG2 &&
       info.vinfo.chroma_site != GST_VIDEO_CHROMA_SITE_UNKNOWN))
    return false;
  int fd[2];
  uint32_t offset[2];
  for (unsigned i = 0; i < 2; i++) {
    guint idx, count;
    gsize skip, base;
    if (m->stride[i] < (int)m->width ||
        !gst_buffer_find_memory(
            b, m->offset[i],
            (gsize)(m->height / (i + 1) - 1) * m->stride[i] + m->width, &idx,
            &count, &skip) ||
        count != 1)
      return false;
    GstMemory *mem = gst_buffer_peek_memory(b, idx);
    if (!gst_is_dmabuf_memory(mem))
      return false;
    gst_memory_get_sizes(mem, &base, NULL);
    if (base + skip > UINT32_MAX)
      return false;
    fd[i] = gst_dmabuf_memory_get_fd(mem);
    offset[i] = base + skip;
  }
  uint32_t handle;
  int timeline_fd;
  if (drmSyncobjCreate(w->drm, 0, &handle))
    return false;
  uint64_t acquire = 1;
  bool ok = !drmSyncobjTimelineSignal(w->drm, &handle, &acquire, 1) &&
            !drmSyncobjHandleToFD(w->drm, handle, &timeline_fd);
  if (!ok || drmSyncobjEventfd(w->drm, handle, 2, w->wake, 0)) {
    if (ok)
      close(timeline_fd);
    drmSyncobjDestroy(w->drm, handle);
    return false;
  }
  struct wp_linux_drm_syncobj_timeline_v1 *timeline =
      wp_linux_drm_syncobj_manager_v1_import_timeline(w->sync_manager,
                                                      timeline_fd);
  close(timeline_fd);
  struct zwp_linux_buffer_params_v1 *params =
      zwp_linux_dmabuf_v1_create_params(w->buffers);
  for (unsigned i = 0; i < 2; i++)
    zwp_linux_buffer_params_v1_add(params, fd[i], i, offset[i], m->stride[i], 0,
                                   0);
  struct wl_buffer *buffer = zwp_linux_buffer_params_v1_create_immed(
      params, m->width, m->height, DRM_FORMAT_NV12, 0);
  zwp_linux_buffer_params_v1_destroy(params);
  struct lease *lease = g_new(struct lease, 1);
  *lease = (struct lease){gst_sample_ref(sample), buffer, handle};
  w->leases = g_list_prepend(w->leases, lease);
  wp_linux_drm_syncobj_surface_v1_set_acquire_point(w->sync, timeline, 0, 1);
  wp_linux_drm_syncobj_surface_v1_set_release_point(w->sync, timeline, 0, 2);
  wp_linux_drm_syncobj_timeline_v1_destroy(timeline);
  if (w->width!=(unsigned)m->width || w->height!=(unsigned)m->height)
    position_bar(w,w->rotated ? m->height : m->width,w->rotated ? m->width : m->height);
  wl_surface_attach(w->surface, buffer, 0, 0);
  wl_surface_damage_buffer(w->surface, 0, 0, m->width, m->height);
  wl_surface_commit(w->surface);
  w->width = m->width;
  w->height = m->height;
  w->submitted++;
  return true;
}
int main(int argc, char **argv) {
  if (argc != 4 || (strcmp(argv[3], "h264") && strcmp(argv[3], "h265")))
    return 2;
  gst_init(NULL, NULL);
  struct window w = {.drm = -1, .wake = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK)};
  w.display = wl_display_connect(NULL);
  if (!w.display || w.wake < 0)
    return 1;
  struct wl_registry *reg = wl_display_get_registry(w.display);
  wl_registry_add_listener(reg, &registry_events, &w);
  if (wl_display_roundtrip(w.display) < 0 || !w.compositor || !w.wm ||
      !w.buffers || !w.sync_manager || !w.seat || !w.input_manager) {
    fputs("Remote window requires linux-dmabuf, DRM timelines and text input\n",
          stderr);
    return 1;
  }
  xdg_wm_base_add_listener(w.wm, &wm_events, &w);
  wl_seat_add_listener(w.seat, &seat_events, &w);
  struct zwp_linux_dmabuf_feedback_v1 *fb =
      zwp_linux_dmabuf_v1_get_default_feedback(w.buffers);
  zwp_linux_dmabuf_feedback_v1_add_listener(fb, &feedback_events, &w);
  if (wl_display_roundtrip(w.display) < 0 || !w.nv12) {
    fputs("No linear NV12 in compositor feedback\n", stderr);
    return 1;
  }
  drmDevicePtr device = NULL;
  if (drmGetDeviceFromDevId(w.device, 0, &device) ||
      !(device->available_nodes & (1 << DRM_NODE_RENDER)))
    return 1;
  w.drm = open(device->nodes[DRM_NODE_RENDER], O_RDWR | O_CLOEXEC);
  drmFreeDevice(&device);
  if (w.drm < 0)
    return 1;
  w.surface = wl_compositor_create_surface(w.compositor);
  w.sync =
      wp_linux_drm_syncobj_manager_v1_get_surface(w.sync_manager, w.surface);
  w.input = zwp_text_input_manager_v3_get_text_input(w.input_manager, w.seat);
  zwp_text_input_v3_add_listener(w.input, &ime_events, &w);
  struct xdg_surface *s = xdg_wm_base_get_xdg_surface(w.wm, w.surface);
  xdg_surface_add_listener(s, &surface_events, &w);
  struct xdg_toplevel *top = xdg_surface_get_toplevel(s);
  xdg_toplevel_add_listener(top, &top_events, &w);
  xdg_toplevel_set_app_id(top, argv[1]);
  xdg_toplevel_set_title(top, argv[2]);
  if (g_str_has_prefix(argv[1],"xr-synapse-9phone.") &&
      (!w.shm || !w.subcompositor || !create_bar(&w))) return 1;
  w.bar_press=-1;
  wl_surface_commit(w.surface);
  while (!w.configured && !w.closing)
    if (wl_display_dispatch(w.display) < 0)
      return 1;
  GError *err = NULL;
  gchar *pipeline = g_strdup_printf(
      "fdsrc fd=0 ! %sparse ! v4l2%sdec capture-io-mode=dmabuf ! "
      "video/x-raw(memory:DMABuf),format=DMA_DRM,drm-format=NV12 ! "
      "appsink name=rx max-buffers=2 drop=true emit-signals=true sync=false "
      "enable-last-sample=false", argv[3], argv[3]);
  GstElement *pipe = gst_parse_launch(pipeline, &err);
  g_free(pipeline);
  if (err || !pipe) {
    fprintf(stderr, "%s hardware decoder pipeline unavailable\n", argv[3]);
    return 1;
  }
  GstAppSink *sink = GST_APP_SINK(gst_bin_get_by_name(GST_BIN(pipe), "rx"));
  g_signal_connect(sink, "propose-allocation", G_CALLBACK(allocation), NULL);
  g_signal_connect(sink, "new-sample", G_CALLBACK(sample_ready), &w);
  GstBus *bus = gst_element_get_bus(pipe);
  gst_bus_set_sync_handler(bus, bus_event, &w, NULL);
  bool ok = gst_element_set_state(pipe, GST_STATE_PLAYING) !=
            GST_STATE_CHANGE_FAILURE;
  while (ok && !w.closing) {
    if (wl_display_dispatch_pending(w.display) < 0)
      break;
    if (!retire_buffers(&w, false)) {
      ok = false;
      break;
    }
    GstSample *sample;
    while ((sample = gst_app_sink_try_pull_sample(sink, 0))) {
      ok = submit(&w, sample);
      gst_sample_unref(sample);
      if (!ok) {
        fputs("Invalid decoder DMA-BUF layout or SDR colour profile\n", stderr);
        break;
      }
    }
    GstMessage *msg =
        gst_bus_pop_filtered(bus, GST_MESSAGE_EOS | GST_MESSAGE_ERROR);
    if (msg) {
      ok = GST_MESSAGE_TYPE(msg) != GST_MESSAGE_ERROR;
      gst_message_unref(msg);
      break;
    }
    if (!ok || w.closing)
      break;
    int flushed = wl_display_flush(w.display);
    if (flushed < 0 && errno != EAGAIN) {
      ok = false;
      break;
    }
    struct pollfd fds[] = {
        {wl_display_get_fd(w.display), POLLIN | (flushed < 0 ? POLLOUT : 0), 0},
        {w.wake, POLLIN, 0}};
    if (poll(fds, 2, -1) < 0) {
      if (errno == EINTR)
        continue;
      ok = false;
      break;
    }
    if (fds[0].revents & (POLLERR | POLLHUP)) {
      ok = false;
      break;
    }
    if (fds[0].revents & POLLIN && wl_display_dispatch(w.display) < 0) {
      ok = false;
      break;
    }
    if (fds[1].revents & POLLIN) {
      eventfd_t count;
      if (eventfd_read(w.wake, &count) < 0 && errno != EAGAIN) {
        ok = false;
        break;
      }
    }
  }
  gst_element_set_state(pipe, GST_STATE_NULL);
  wl_surface_attach(w.surface, NULL, 0, 0);
  wl_surface_commit(w.surface);
  if (w.bar) {
    wl_subsurface_destroy(w.bar_role);
    wl_surface_destroy(w.bar);
    wl_buffer_destroy(w.bar_buffer);
  }
  xdg_toplevel_destroy(top);
  xdg_surface_destroy(s);
  wl_surface_destroy(w.surface);
  wl_display_roundtrip(w.display);
  retire_buffers(&w, true);
  gst_object_unref(bus);
  gst_object_unref(sink);
  gst_object_unref(pipe);
  xkb_state_unref(w.key_state);
  wl_display_disconnect(w.display);
  close(w.drm);
  close(w.wake);
  fprintf(stderr, "Android window submitted=%u released_before_disconnect=%u\n",
          w.submitted, w.released);
  return ok ? 0 : 1;
}
