// SPDX-License-Identifier: GPL-3.0-or-later
// An immutable shm strip is a child surface. Video stays on its NV12 DMA-BUF.
enum { BAR_SLOT = 56, BAR_WIDTH = BAR_SLOT * 6, BAR_HEIGHT = 48 };
static const char *const bar_actions[] = {"back", "home", "recent", "clipboard", "files", "rotate"};
static const uint16_t bar_symbols[6][12] = {
  {0,0x040,0x0c0,0x180,0x300,0x7fc,0x7fc,0x300,0x180,0x0c0,0x040,0},
  {0,0x060,0x0f0,0x198,0x30c,0x606,0x204,0x264,0x264,0x264,0x3fc,0},
  {0,0x3fc,0x204,0x204,0x7e4,0x424,0x424,0x424,0x43c,0x420,0x7e0,0},
  {0x0f0,0x198,0x3fc,0x204,0x204,0x2f4,0x204,0x2f4,0x204,0x204,0x3fc,0},
  {0,0,0x780,0x4c0,0x47e,0x402,0x402,0x402,0x402,0x7fe,0,0},
  {0,0x078,0x08c,0x106,0x302,0x702,0,0x40e,0x40c,0x608,0x310,0x1e0}
};
static bool create_bar(struct window *w) {
  const int bytes = BAR_WIDTH * BAR_HEIGHT * 4;
  int fd = memfd_create("phone-window-controls", MFD_CLOEXEC);
  if (fd < 0) return false;
  if (ftruncate(fd, bytes) < 0) { close(fd); return false; }
  uint32_t *pixels = mmap(NULL, bytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
  if (pixels == MAP_FAILED) { close(fd); return false; }
  for (int y=0; y<BAR_HEIGHT; y++) {
    for (int x=0; x<BAR_WIDTH; x++) {
      int slot=x/BAR_SLOT, cx=x%BAR_SLOT;
      bool glyph = cx>=16 && cx<40 && y>=12 && y<36 &&
          (bar_symbols[slot][(y-12)/2] & (1u << (11-(cx-16)/2)));
      pixels[y*BAR_WIDTH+x] = glyph ? 0xffe2f2ff : cx==0 ? 0xff36536b : 0xff17344b;
    }
  }
  munmap(pixels,bytes);
  struct wl_shm_pool *pool=wl_shm_create_pool(w->shm,fd,bytes);
  close(fd);
  w->bar_buffer=wl_shm_pool_create_buffer(pool,0,BAR_WIDTH,BAR_HEIGHT,BAR_WIDTH*4,WL_SHM_FORMAT_ARGB8888);
  wl_shm_pool_destroy(pool);
  w->bar=wl_compositor_create_surface(w->compositor);
  w->bar_role=wl_subcompositor_get_subsurface(w->subcompositor,w->bar,w->surface);
  wl_surface_attach(w->bar,w->bar_buffer,0,0);
  wl_surface_damage_buffer(w->bar,0,0,BAR_WIDTH,BAR_HEIGHT);
  wl_surface_commit(w->bar);
  return true;
}
static void position_bar(struct window *w, int width,int height) {
  if (w->bar_role) wl_subsurface_set_position(w->bar_role,(width-BAR_WIDTH)/2,height);
}
static void bar_button(struct window *w,uint32_t state) {
  int hit = w->x >= 0 && w->x < BAR_WIDTH && w->y >= 0 && w->y < BAR_HEIGHT
            ? (int)w->x / BAR_SLOT : -1;
  if (state == WL_POINTER_BUTTON_STATE_PRESSED) { w->bar_press=hit; return; }
  if (hit >= 0 && hit == w->bar_press) {
    if (hit == 5) {
      w->rotated = !w->rotated;
      wl_surface_set_buffer_transform(w->surface, w->rotated ? WL_OUTPUT_TRANSFORM_90 : WL_OUTPUT_TRANSFORM_NORMAL);
      position_bar(w,w->rotated ? w->height : w->width,w->rotated ? w->width : w->height);
      wl_surface_commit(w->surface);
    } else {
      printf("{\"op\":\"toolbar\",\"action\":\"%s\"}\n",bar_actions[hit]);
      fflush(stdout);
    }
  }
  w->bar_press = -1;
}
