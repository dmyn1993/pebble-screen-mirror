#include <pebble.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "tinflate.h"

// ---------------------------------------------------------------------------
// Wire protocol (AppMessage keys are numeric on purpose: the Android companion
// and the watch app are versioned together, so no generated message_keys header
// is needed).
// ---------------------------------------------------------------------------

enum {
  MK_KIND = 1,
  MK_SEQ = 2,
  MK_FRAME = 3,
  MK_TILE_START = 4,
  MK_TILE_COUNT = 5,
  MK_FLAGS = 6,
  MK_DATA = 7,
  MK_CMD = 8,
  MK_X = 9,
  MK_Y = 10,
  MK_WIDTH = 11,
  MK_HEIGHT = 12,
  MK_MAX_OFF = 13,
  MK_MODE = 14,
  MK_TEXT = 15,
  MK_VERSION = 16,
  MK_MAX_INBOX = 17,
  MK_DURATION = 18,
  MK_POINT_COUNT = 19,
  MK_PALETTE = 20,
};

enum {
  KIND_CONFIG = 1,
  KIND_FRAME = 2,
  KIND_STATUS = 3,

  KIND_HELLO = 10,
  KIND_TOUCH = 11,
  KIND_PAN = 12,
  KIND_KEY = 13,
  KIND_REQUEST = 14,
  KIND_PATH = 15,
  KIND_MODE = 16,
  KIND_PREVIEW = 17,
};

enum {
  FRAME_FINAL = 1 << 0,
  FRAME_KEYFRAME = 1 << 1,
  // Protocol v5: colour payload is one raw-deflate stream of fixed
  // (uint16 index + 32 packed bytes) records, used when it fits in one message.
  FRAME_DEFLATE = 1 << 2,
};

enum {
  CONFIG_FLAG_MIRRORING = 1 << 0,
  CONFIG_FLAG_COLOR = 1 << 1,
  // HELLO flag (protocol v3+): 16-colour 4-bit palette format supported.
  // Protocol v4 additionally RLE-compresses colour tile records. Bit 1 was
  // the old v2 6-colour format; new watchapps do not set it, so old APKs stay
  // mono with this PBW instead of misparsing colour tiles.
  HELLO_FLAG_COLOR_4BIT = 1 << 2,
};

enum {
  TOUCH_DOWN = 1,
  TOUCH_MOVE = 2,
  TOUCH_UP = 3,
  TOUCH_TAP = 4,
  TOUCH_LONG = 5,
};

enum {
  KEY_BACK = 1,
  KEY_HOME = 2,
  KEY_RECENTS = 3,
};

enum {
  MODE_VIEWPORT = 0,
  MODE_FIT = 1,
};

#define PROTO_VERSION 5
#define TILE_BYTES 8
#define TILE_RECORD_BYTES 10
#define COLOR_TILE_DATA_BYTES 32
// Raw encoded tile record size before protocol v4 RLE (see handle_frame).
#define COLOR_TILE_RECORD_BYTES 34
#define PAN_STEP 24
#define CONNECTION_TIMEOUT_MS 9000
// If a frame stays open this long without another chunk, assume the final
// chunk was lost and request a fresh keyframe (prevents partial/raw residue).
#define FRAME_STALL_TIMEOUT_MS 800

// ---------------------------------------------------------------------------
// State
// ---------------------------------------------------------------------------

static Window *s_window;
static Layer *s_canvas;

static GBitmap *s_display;
static GBitmap *s_staging;
// Colour mode (protocol v4): a 200x228 GBitmapFormat8Bit display bitmap.
// Colour tile records carry RLE-compressed 4-bit palette indices (two pixels
// per byte, high nibble first); the 16-colour frame palette arrives in
// MK_PALETTE and is expanded to GColor8 pixels when a tile is applied.
static GBitmap *s_color_display;
static int s_color_width;
static int s_color_height;
static bool s_color_mode;
static bool s_color_ready;
static uint8_t s_color_palette[16];
// One-message deflate colour frames inflate here. Keyframes have 725 tiles;
// 725 * 34 bytes = 24,650 bytes (the emery app has 128 KB of RAM).
#define MAX_COLOR_FRAME_TILES 725
static uint8_t s_raw_frame[MAX_COLOR_FRAME_TILES * COLOR_TILE_RECORD_BYTES];
static int s_width;
static int s_height;
static int s_stride;
static int s_tiles_x;
static int s_tiles_y;

static bool s_have_frame;
static bool s_connected;
static bool s_mirroring;
static int s_max_off;
static int s_view_off;
static int s_mode;

static uint16_t s_frame_id;
static uint16_t s_last_frame_id;
static bool s_frame_open;
static bool s_frame_keyframe;
// Expected KEY_TILE_START of the next chunk in the open frame.
static int s_frame_expected_start;
static AppTimer *s_frame_stall_timer;
static uint32_t s_last_rx_ms;
static char s_status_text[80];

static bool s_touch_enabled;
static bool s_touch_subscribed;
static bool s_touch_active;
static bool s_touch_moved;
static int s_touch_start_x;
static int s_touch_start_y;
static uint32_t s_touch_down_ms;
static bool s_pending_touch;
static uint8_t s_pending_action;
static int s_pending_up_x;
static int s_pending_up_y;
static uint16_t s_pending_duration;
static AppTimer *s_touch_retry_timer;
static uint32_t s_preview_last_ms;
static int s_preview_last_x;
static int s_preview_last_y;

#define MAX_PATH_POINTS 256
static int16_t s_path_x[MAX_PATH_POINTS];
static int16_t s_path_y[MAX_PATH_POINTS];
static uint16_t s_path_count;
static uint8_t s_path_buffer[MAX_PATH_POINTS * 4];
static uint16_t s_path_duration_ms;
static bool s_pending_path;
static AppTimer *s_path_retry_timer;
static AppTimer *s_timeout_timer;
static int s_heartbeat_ticks;
static uint16_t s_session_id;

static GFont s_font_title;
static GFont s_font_body;
static GFont s_font_small;

// ---------------------------------------------------------------------------
// Small helpers
// ---------------------------------------------------------------------------

static int iabs(int v) { return v < 0 ? -v : v; }

static uint32_t now_ms(void) {
  // time_ms() only returns the 0..999 millisecond part of the current second;
  // using it directly as a monotonic clock wraps every second and turns a
  // quick gesture into a huge duration. Combine seconds + ms and let uint32
  // arithmetic handle the ~49-day wrap.
  time_t seconds = 0;
  uint16_t millis = time_ms(&seconds, NULL);
  return (uint32_t)seconds * 1000u + millis;
}

static int tuple_int(DictionaryIterator *iter, uint32_t key, int fallback) {
  Tuple *tuple = dict_find(iter, key);
  if (!tuple) {
    return fallback;
  }
  if (tuple->type == TUPLE_UINT) {
    switch (tuple->length) {
      case 1:
        return tuple->value->uint8;
      case 2:
        return tuple->value->uint16;
      case 4:
        return (int)tuple->value->uint32;
      default:
        return fallback;
    }
  }
  if (tuple->type == TUPLE_INT) {
    switch (tuple->length) {
      case 1:
        return tuple->value->int8;
      case 2:
        return tuple->value->int16;
      case 4:
        return tuple->value->int32;
      default:
        return fallback;
    }
  }
  return fallback;
}

static void copy_status_text(const char *text) {
  if (!text) {
    s_status_text[0] = '\0';
    return;
  }
  strncpy(s_status_text, text, sizeof(s_status_text) - 1);
  s_status_text[sizeof(s_status_text) - 1] = '\0';
}

// ---------------------------------------------------------------------------
// Bitmaps and tiles
// ---------------------------------------------------------------------------

static int tile_count_total(void) { return s_tiles_x * s_tiles_y; }

static void destroy_color_bitmap(void) {
  if (s_color_display) {
    gbitmap_destroy(s_color_display);
    s_color_display = NULL;
  }
  s_color_width = 0;
  s_color_height = 0;
  s_color_ready = false;
}

static bool ensure_color_bitmap(int width, int height) {
  if (s_color_display && s_color_width == width && s_color_height == height) {
    return true;
  }
  destroy_color_bitmap();
  s_color_display = gbitmap_create_blank(GSize(width, height), GBitmapFormat8Bit);
  if (!s_color_display) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "Unable to allocate %dx%d 8-bit colour bitmap",
            width, height);
    return false;
  }
  s_color_width = width;
  s_color_height = height;
  s_color_ready = true;
  APP_LOG(APP_LOG_LEVEL_INFO, "Colour bitmap %dx%d stride=%d", width, height,
          gbitmap_get_bytes_per_row(s_color_display));
  return true;
}

static bool ensure_bitmaps(int width, int height) {
  if (width <= 0 || height <= 0) {
    return false;
  }
  if (s_display && s_staging && s_width == width && s_height == height) {
    return true;
  }

  if (s_display) {
    gbitmap_destroy(s_display);
    s_display = NULL;
  }
  if (s_staging) {
    gbitmap_destroy(s_staging);
    s_staging = NULL;
  }

  s_display = gbitmap_create_blank(GSize(width, height), GBitmapFormat1Bit);
  s_staging = gbitmap_create_blank(GSize(width, height), GBitmapFormat1Bit);
  if (!s_display || !s_staging) {
    APP_LOG(APP_LOG_LEVEL_ERROR, "Unable to allocate %dx%d 1-bit bitmaps", width, height);
    if (s_display) {
      gbitmap_destroy(s_display);
      s_display = NULL;
    }
    if (s_staging) {
      gbitmap_destroy(s_staging);
      s_staging = NULL;
    }
    return false;
  }

  s_width = width;
  s_height = height;
  s_stride = gbitmap_get_bytes_per_row(s_display);
  s_tiles_x = (width + TILE_BYTES - 1) / TILE_BYTES;
  s_tiles_y = (height + TILE_BYTES - 1) / TILE_BYTES;
  s_have_frame = false;
  s_frame_open = false;
  s_frame_keyframe = false;
  s_frame_expected_start = 0;
  s_view_off = 0;
  s_frame_id = 0;
  s_last_frame_id = 0;

  APP_LOG(APP_LOG_LEVEL_INFO, "Bitmap %dx%d stride=%d tiles=%dx%d total=%d",
          width, height, s_stride, s_tiles_x, s_tiles_y, tile_count_total());
  return true;
}

static void apply_tile(uint16_t index, const uint8_t *tile) {
  if (!s_staging || index >= tile_count_total()) {
    return;
  }

  int tx = index % s_tiles_x;
  int ty = index / s_tiles_x;
  uint8_t *base = gbitmap_get_data(s_staging);
  int stride = gbitmap_get_bytes_per_row(s_staging);

  for (int row = 0; row < TILE_BYTES; row++) {
    int y = ty * TILE_BYTES + row;
    if (y >= s_height) {
      break;
    }
    base[y * stride + tx] = tile[row];
  }
}

static void apply_color_tile(uint16_t index, const uint8_t *payload) {
  if (!s_color_ready || !s_color_display || index >= tile_count_total()) {
    return;
  }
  int tx = index % s_tiles_x;
  int ty = index / s_tiles_x;
  int stride = gbitmap_get_bytes_per_row(s_color_display);
  uint8_t *base = gbitmap_get_data(s_color_display);
  for (int row = 0; row < TILE_BYTES; row++) {
    int y = ty * TILE_BYTES + row;
    if (y >= s_height) {
      break;
    }
    int rowOffset = y * stride;
    for (int col = 0; col < TILE_BYTES; col++) {
      int x = tx * TILE_BYTES + col;
      if (x >= s_width) {
        break;
      }
      int pixel = row * TILE_BYTES + col;
      uint8_t packed = payload[pixel >> 1];
      int colorIndex = (pixel & 1) ? (packed & 0x0F) : (packed >> 4);
      base[rowOffset + x] = s_color_palette[colorIndex & 0x0F];
    }
  }
}

static void begin_frame(uint16_t frame_id, bool keyframe) {
  s_frame_id = frame_id;
  s_frame_open = true;
  s_frame_keyframe = keyframe;
  s_frame_expected_start = 0;

  if (s_color_mode) {
    // Colour frames write pixels directly into the 8-bit display bitmap; no
    // staging copy is needed (keyframes include every tile).
    return;
  }

  uint8_t *staging = gbitmap_get_data(s_staging);
  if (keyframe) {
    memset(staging, 0, (size_t)s_stride * s_height);
  } else {
    memcpy(staging, gbitmap_get_data(s_display), (size_t)s_stride * s_height);
  }
}

// ---------------------------------------------------------------------------
// Outgoing messages
// ---------------------------------------------------------------------------

static void send_hello(void) {
  DictionaryIterator *iter;
  if (app_message_outbox_begin(&iter) != APP_MSG_OK) {
    return;
  }

  dict_write_uint8(iter, MK_KIND, KIND_HELLO);
  dict_write_uint16(iter, MK_SEQ, s_session_id);
  dict_write_uint16(iter, MK_WIDTH, (uint16_t)s_width);
  dict_write_uint16(iter, MK_HEIGHT, (uint16_t)s_height);
  dict_write_uint16(iter, MK_VERSION, PROTO_VERSION);
  dict_write_uint32(iter, MK_MAX_INBOX, app_message_inbox_size_maximum());
  dict_write_uint8(iter, MK_FLAGS, s_color_ready ? HELLO_FLAG_COLOR_4BIT : 0);

  if (app_message_outbox_send() != APP_MSG_OK) {
    APP_LOG(APP_LOG_LEVEL_WARNING, "HELLO send failed");
  }
}

static bool send_touch_ex(uint8_t action, int x, int y, uint16_t duration_ms) {
  DictionaryIterator *iter;
  if (app_message_outbox_begin(&iter) != APP_MSG_OK) {
    return false;
  }

  dict_write_uint8(iter, MK_KIND, KIND_TOUCH);
  dict_write_uint8(iter, MK_CMD, action);
  dict_write_uint16(iter, MK_X, (uint16_t)x);
  dict_write_uint16(iter, MK_Y, (uint16_t)y);
  if (duration_ms > 0) {
    dict_write_uint16(iter, MK_DURATION, duration_ms);
  }
  return app_message_outbox_send() == APP_MSG_OK;
}

static bool send_touch(uint8_t action, int x, int y) {
  return send_touch_ex(action, x, y, 0);
}

static void path_reset(void) {
  s_path_count = 0;
}

static void path_add(int x, int y) {
  if (s_path_count >= MAX_PATH_POINTS) {
    return;
  }
  if (s_path_count > 0
      && s_path_x[s_path_count - 1] == x
      && s_path_y[s_path_count - 1] == y) {
    return;
  }
  s_path_x[s_path_count] = (int16_t)x;
  s_path_y[s_path_count] = (int16_t)y;
  s_path_count++;
}

static bool send_path(void) {
  if (s_path_count < 2) {
    return false;
  }
  DictionaryIterator *iter;
  if (app_message_outbox_begin(&iter) != APP_MSG_OK) {
    return false;
  }

  for (uint16_t i = 0; i < s_path_count; i++) {
    s_path_buffer[i * 4 + 0] = (uint8_t)(s_path_x[i] & 0xff);
    s_path_buffer[i * 4 + 1] = (uint8_t)((s_path_x[i] >> 8) & 0xff);
    s_path_buffer[i * 4 + 2] = (uint8_t)(s_path_y[i] & 0xff);
    s_path_buffer[i * 4 + 3] = (uint8_t)((s_path_y[i] >> 8) & 0xff);
  }
  dict_write_uint8(iter, MK_KIND, KIND_PATH);
  dict_write_uint16(iter, MK_POINT_COUNT, s_path_count);
  dict_write_uint16(iter, MK_DURATION, s_path_duration_ms);
  dict_write_data(iter, MK_DATA, s_path_buffer, (uint16_t)(s_path_count * 4));
  return app_message_outbox_send() == APP_MSG_OK;
}

static void path_retry_callback(void *data) {
  s_path_retry_timer = NULL;
  if (s_pending_path) {
    if (send_path()) {
      s_pending_path = false;
    } else {
      s_path_retry_timer = app_timer_register(120, path_retry_callback, NULL);
    }
  }
}

static void send_pan(int offset) {
  DictionaryIterator *iter;
  if (app_message_outbox_begin(&iter) != APP_MSG_OK) {
    return;
  }

  dict_write_uint8(iter, MK_KIND, KIND_PAN);
  dict_write_uint16(iter, MK_Y, (uint16_t)offset);
  app_message_outbox_send();
}

static void send_key(uint8_t key) {
  DictionaryIterator *iter;
  if (app_message_outbox_begin(&iter) != APP_MSG_OK) {
    return;
  }

  dict_write_uint8(iter, MK_KIND, KIND_KEY);
  dict_write_uint8(iter, MK_CMD, key);
  app_message_outbox_send();
}

static void send_mode(uint8_t mode) {
  DictionaryIterator *iter;
  if (app_message_outbox_begin(&iter) != APP_MSG_OK) {
    return;
  }

  dict_write_uint8(iter, MK_KIND, KIND_MODE);
  dict_write_uint8(iter, MK_CMD, mode);
  app_message_outbox_send();
}

// Lightweight visual-only touch sample for the phone-side trail overlay. This
// is deliberately separate from KIND_TOUCH/KIND_PATH, which perform injection.
static void send_preview(uint8_t action, int x, int y) {
  s_preview_last_ms = now_ms();
  s_preview_last_x = x;
  s_preview_last_y = y;

  DictionaryIterator *iter;
  if (app_message_outbox_begin(&iter) != APP_MSG_OK) {
    return;
  }

  dict_write_uint8(iter, MK_KIND, KIND_PREVIEW);
  dict_write_uint8(iter, MK_CMD, action);
  dict_write_uint16(iter, MK_X, x);
  dict_write_uint16(iter, MK_Y, y);
  app_message_outbox_send();
}

static void request_keyframe(void) {
  DictionaryIterator *iter;
  if (app_message_outbox_begin(&iter) != APP_MSG_OK) {
    return;
  }

  dict_write_uint8(iter, MK_KIND, KIND_REQUEST);
  dict_write_uint8(iter, MK_CMD, 1);
  app_message_outbox_send();
}

static void frame_stall_callback(void *data) {
  s_frame_stall_timer = NULL;
  if (s_frame_open) {
    APP_LOG(APP_LOG_LEVEL_WARNING,
            "Frame %u stalled (missing final chunk); requesting keyframe",
            s_frame_id);
    s_frame_open = false;
    s_frame_keyframe = false;
    s_frame_expected_start = 0;
    request_keyframe();
  }
}

static void cancel_frame_stall_timer(void) {
  if (s_frame_stall_timer) {
    app_timer_cancel(s_frame_stall_timer);
    s_frame_stall_timer = NULL;
  }
}

// Re-armed on every chunk, so an in-progress multi-chunk frame is fine; only a
// genuinely stalled frame triggers recovery.
static void arm_frame_stall_timer(void) {
  cancel_frame_stall_timer();
  s_frame_stall_timer =
      app_timer_register(FRAME_STALL_TIMEOUT_MS, frame_stall_callback, NULL);
}

static void touch_retry_callback(void *data) {
  s_touch_retry_timer = NULL;
  if (s_pending_touch) {
    if (send_touch_ex(s_pending_action, s_pending_up_x, s_pending_up_y,
                      s_pending_duration)) {
      s_pending_touch = false;
    } else {
      s_touch_retry_timer = app_timer_register(120, touch_retry_callback, NULL);
    }
  }
}

// ---------------------------------------------------------------------------
// Incoming messages
// ---------------------------------------------------------------------------

static void reset_to_splash(void) {
  s_have_frame = false;
  s_frame_open = false;
  s_frame_keyframe = false;
  s_frame_expected_start = 0;
  s_frame_id = 0;
  s_last_frame_id = 0;
  cancel_frame_stall_timer();
  s_view_off = 0;
  s_touch_active = false;
  s_pending_touch = false;
  s_pending_path = false;
  s_path_count = 0;

  if (s_touch_retry_timer) {
    app_timer_cancel(s_touch_retry_timer);
    s_touch_retry_timer = NULL;
  }
  if (s_path_retry_timer) {
    app_timer_cancel(s_path_retry_timer);
    s_path_retry_timer = NULL;
  }

  if (s_canvas) {
    layer_mark_dirty(s_canvas);
  }
}

static void handle_config(DictionaryIterator *iter) {
  int width = tuple_int(iter, MK_WIDTH, s_width);
  int height = tuple_int(iter, MK_HEIGHT, s_height);
  int max_off = tuple_int(iter, MK_MAX_OFF, 0);
  int mode = tuple_int(iter, MK_MODE, MODE_VIEWPORT);
  int flags = tuple_int(iter, MK_FLAGS, 0);

  if (width > 0 && height > 0 && (width != s_width || height != s_height)) {
    if (!ensure_bitmaps(width, height)) {
      return;
    }
  }

  s_max_off = max_off > 0 ? max_off : 0;
  s_mode = mode == MODE_FIT ? MODE_FIT : MODE_VIEWPORT;

  bool want_color = (flags & CONFIG_FLAG_COLOR) != 0;
  if (want_color) {
    ensure_color_bitmap(s_width, s_height);
    s_color_mode = s_color_ready
        && s_color_width == s_width && s_color_height == s_height;
    if (s_color_mode) {
      memset(s_color_palette, 0xc0, sizeof(s_color_palette));
    }
  } else {
    s_color_mode = false;
  }
  if (s_view_off > s_max_off) {
    s_view_off = s_max_off;
  }
  s_mirroring = (flags & CONFIG_FLAG_MIRRORING) != 0;
  s_connected = true;
  s_last_rx_ms = now_ms();

  // A config starts a new stream. The phone always follows it with a keyframe.
  s_frame_open = false;
  s_frame_keyframe = false;
  s_frame_expected_start = 0;
  s_frame_id = 0;
  s_last_frame_id = 0;
  cancel_frame_stall_timer();

  Tuple *text = dict_find(iter, MK_TEXT);
  copy_status_text(text ? text->value->cstring : NULL);

  APP_LOG(APP_LOG_LEVEL_INFO, "CONFIG %dx%d max_off=%d mode=%d flags=%d",
          s_width, s_height, s_max_off, s_mode, flags);
  if (!s_mirroring && s_have_frame) {
    reset_to_splash();
  } else {
    layer_mark_dirty(s_canvas);
  }

  if (s_mirroring) {
    request_keyframe();
  }
}

static void handle_status(DictionaryIterator *iter) {
  int flags = tuple_int(iter, MK_FLAGS, 0);
  Tuple *text = dict_find(iter, MK_TEXT);

  bool was_connected = s_connected;
  bool was_mirroring = s_mirroring;
  char old_status[sizeof(s_status_text)];
  strcpy(old_status, s_status_text);

  s_connected = true;
  s_last_rx_ms = now_ms();
  s_mirroring = (flags & 1) != 0;
  copy_status_text(text ? text->value->cstring : NULL);

  if (!s_mirroring && s_have_frame) {
    reset_to_splash();
  } else if (!was_connected || was_mirroring != s_mirroring
      || strcmp(old_status, s_status_text) != 0) {
    layer_mark_dirty(s_canvas);
  }
}

// Run-length decoder for colour tile payloads (protocol v4). Each tile
// decodes to exactly COLOR_TILE_DATA_BYTES packed 4-bit pixel bytes; mirrors
// ColorTileRle.java on the phone. Returns consumed bytes or -1 on bad input.
static int rle_decode_color_tile(const uint8_t *src, int len, uint8_t *out) {
  int p = 0;
  int o = 0;
  while (o < COLOR_TILE_DATA_BYTES) {
    if (p >= len) {
      return -1;
    }
    uint8_t control = src[p++];
    if (control & 0x80) {
      int n = (control & 0x7F) + 1;
      if (p >= len || o + n > COLOR_TILE_DATA_BYTES) {
        return -1;
      }
      uint8_t value = src[p++];
      memset(out + o, value, (size_t)n);
      o += n;
    } else {
      int n = control + 1;
      if (p + n > len || o + n > COLOR_TILE_DATA_BYTES) {
        return -1;
      }
      memcpy(out + o, src + p, (size_t)n);
      p += n;
      o += n;
    }
  }
  return p;
}

static void handle_frame(DictionaryIterator *iter) {
  if (!s_display || !s_staging) {
    return;
  }

  int frame_id = tuple_int(iter, MK_FRAME, -1);
  int start = tuple_int(iter, MK_TILE_START, -1);
  int count = tuple_int(iter, MK_TILE_COUNT, 0);
  int flags = tuple_int(iter, MK_FLAGS, 0);
  Tuple *data = dict_find(iter, MK_DATA);

  if (frame_id < 0 || start < 0 || count <= 0 || !data
      || data->type != TUPLE_BYTE_ARRAY) {
    return;
  }
  if (!s_color_mode && data->length < (uint32_t)(count * TILE_RECORD_BYTES)) {
    APP_LOG(APP_LOG_LEVEL_WARNING, "Short frame payload: %d bytes for %d tiles",
            (int)data->length, count);
    s_frame_open = false;
    cancel_frame_stall_timer();
    request_keyframe();
    return;
  }

  uint16_t frame = (uint16_t)frame_id;
  bool is_keyframe = (flags & FRAME_KEYFRAME) != 0;
  s_connected = true;
  s_last_rx_ms = now_ms();
  arm_frame_stall_timer();

  // Frame ordering / base validation. Every delta is diffed against the
  // immediately preceding frame, so a delta may only be applied when it is
  // exactly lastCompleted+1 and no other frame is open. Anything else would
  // leave stale tiles from an older video frame on screen; reject it and ask
  // for a self-contained keyframe instead. Keyframes rebuild all 725 tiles and
  // are safe to accept even across a gap.
  if (s_frame_open && frame == s_frame_id) {
    // Continuation chunk of the current frame.
  } else if (s_frame_open && (int16_t)(frame - s_frame_id) < 0) {
    // Stale chunk of an older, already abandoned frame.
    APP_LOG(APP_LOG_LEVEL_DEBUG, "Drop stale frame chunk %u (open %u)",
            frame, s_frame_id);
    return;
  } else if (s_frame_open) {
    // A newer frame arrived before the current one finished.
    if (is_keyframe && start == 0) {
      APP_LOG(APP_LOG_LEVEL_WARNING,
              "Frame %u interrupted by keyframe %u", s_frame_id, frame);
      begin_frame(frame, true);
    } else {
      APP_LOG(APP_LOG_LEVEL_WARNING,
              "Frame %u arrived while %u open; requesting keyframe",
              frame, s_frame_id);
      request_keyframe();
      return;
    }
  } else {
    if (s_last_frame_id != 0 && (int16_t)(frame - s_last_frame_id) <= 0) {
      // Duplicate or older completed frame (e.g. reordered pipeline).
      return;
    }
    if (start != 0) {
      // First chunk of this frame was lost.
      APP_LOG(APP_LOG_LEVEL_WARNING, "Lost first chunk of frame %u", frame);
      request_keyframe();
      return;
    }
    if (!is_keyframe
        && (s_last_frame_id == 0
            || frame != (uint16_t)(s_last_frame_id + 1))) {
      // Delta on an unknown/wrong base: never apply it.
      APP_LOG(APP_LOG_LEVEL_WARNING,
              "Unexpected delta frame %u (last %u); requesting keyframe",
              frame, s_last_frame_id);
      request_keyframe();
      return;
    }
    begin_frame(frame, is_keyframe);
  }

  if (start != s_frame_expected_start) {
    // A chunk in the middle of this frame was lost or reordered. Applying the
    // rest would leave holes; invalidate the frame and request a keyframe.
    APP_LOG(APP_LOG_LEVEL_WARNING,
            "Frame %u chunk offset mismatch: got %d expected %d",
            frame, start, s_frame_expected_start);
    s_frame_open = false;
    s_frame_keyframe = false;
    s_frame_expected_start = 0;
    cancel_frame_stall_timer();
    request_keyframe();
    return;
  }

  // Only accepted messages may update the palette. Copying it before the
  // ordering checks let a rejected/reordered frame overwrite the palette while
  // a buffered RLE frame (applied at FINAL) was still being assembled.
  if (s_color_mode) {
    Tuple *palette = dict_find(iter, MK_PALETTE);
    if (palette && palette->type == TUPLE_BYTE_ARRAY && palette->length >= 16) {
      memcpy(s_color_palette, palette->value->data, 16);
    }
  }

  const uint8_t *p = data->value->data;
  const uint8_t *end = p + data->length;
  if (s_color_mode && (flags & FRAME_DEFLATE)) {
    // Whole compressed frame in one message: inflate then apply fixed records.
    if (!(flags & FRAME_FINAL)) {
      s_frame_open = false;
      cancel_frame_stall_timer();
      request_keyframe();
      return;
    }
    unsigned int expected = (unsigned int)count * COLOR_TILE_RECORD_BYTES;
    if (expected == 0 || expected > sizeof(s_raw_frame)) {
      APP_LOG(APP_LOG_LEVEL_WARNING, "Bad deflate tile count %d", count);
      s_frame_open = false;
      cancel_frame_stall_timer();
      request_keyframe();
      return;
    }
    unsigned int rawLen = expected;
    int result = tinflate_uncompress(s_raw_frame, &rawLen,
                                     data->value->data, data->length);
    if (result != TINF_OK || rawLen != expected) {
      APP_LOG(APP_LOG_LEVEL_WARNING, "Deflate frame failed: %d (%u/%u)",
              result, rawLen, expected);
      s_frame_open = false;
      cancel_frame_stall_timer();
      request_keyframe();
      return;
    }
  } else if (s_color_mode) {
    // RLE fallback frames can span several AppMessages. Buffer the decoded
    // fixed records in s_raw_frame instead of writing the display incrementally:
    // the display is only touched at FINAL below, so a redraw triggered while a
    // multi-chunk frame is in progress can never show a mix of old and new tiles
    // (the "random blocks from the previous video frame" symptom).
    if (start + count > MAX_COLOR_FRAME_TILES) {
      APP_LOG(APP_LOG_LEVEL_WARNING, "RLE frame too large: start=%d count=%d",
              start, count);
      s_frame_open = false;
      cancel_frame_stall_timer();
      request_keyframe();
      return;
    }
    uint8_t *dst = s_raw_frame + (size_t)start * COLOR_TILE_RECORD_BYTES;
    for (int i = 0; i < count; i++) {
      if (p + 2 > end) {
        APP_LOG(APP_LOG_LEVEL_WARNING, "Truncated colour tile index");
        s_frame_open = false;
        cancel_frame_stall_timer();
        request_keyframe();
        return;
      }
      uint16_t index = (uint16_t)(p[0] | (p[1] << 8));
      p += 2;
      uint8_t tile[COLOR_TILE_DATA_BYTES];
      int consumed = rle_decode_color_tile(p, (int)(end - p), tile);
      if (consumed < 0) {
        APP_LOG(APP_LOG_LEVEL_WARNING, "Bad RLE colour tile");
        s_frame_open = false;
        cancel_frame_stall_timer();
        request_keyframe();
        return;
      }
      p += consumed;
      dst[0] = (uint8_t)(index & 0xff);
      dst[1] = (uint8_t)((index >> 8) & 0xff);
      memcpy(dst + 2, tile, COLOR_TILE_DATA_BYTES);
      dst += COLOR_TILE_RECORD_BYTES;
    }
  } else {
    for (int i = 0; i < count; i++) {
      uint16_t index = (uint16_t)(p[0] | (p[1] << 8));
      apply_tile(index, p + 2);
      p += TILE_RECORD_BYTES;
    }
  }

  s_frame_expected_start += count;
  if (flags & FRAME_FINAL) {
    if (s_frame_keyframe && s_frame_expected_start != tile_count_total()) {
      APP_LOG(APP_LOG_LEVEL_WARNING,
              "Incomplete keyframe %u (%d/%d tiles); requesting keyframe",
              frame, s_frame_expected_start, tile_count_total());
      s_frame_open = false;
      s_frame_keyframe = false;
      s_frame_expected_start = 0;
      cancel_frame_stall_timer();
      request_keyframe();
      return;
    }
    if (s_color_mode) {
      // Apply the whole frame in one go, then mark the layer dirty once. This
      // makes multi-chunk RLE keyframes/deltas atomic with respect to redraws.
      const uint8_t *rp = s_raw_frame;
      for (int i = 0; i < s_frame_expected_start; i++) {
        uint16_t index = (uint16_t)(rp[0] | (rp[1] << 8));
        apply_color_tile(index, rp + 2);
        rp += COLOR_TILE_RECORD_BYTES;
      }
    } else {
      memcpy(gbitmap_get_data(s_display), gbitmap_get_data(s_staging),
             (size_t)s_stride * s_height);
    }
    s_have_frame = true;
    s_connected = true;
    s_last_rx_ms = now_ms();
    s_frame_open = false;
    s_frame_keyframe = false;
    s_frame_expected_start = 0;
    s_last_frame_id = frame;
    cancel_frame_stall_timer();
    layer_mark_dirty(s_canvas);
    APP_LOG(APP_LOG_LEVEL_DEBUG, "Frame %u applied (%d tiles, flags=%d)",
            frame, count, flags);
  }
}

static void inbox_received_callback(DictionaryIterator *iter, void *context) {
  int kind = tuple_int(iter, MK_KIND, -1);
  if (kind < 0) {
    return;
  }

  switch (kind) {
    case KIND_CONFIG:
      handle_config(iter);
      break;
    case KIND_FRAME:
      handle_frame(iter);
      break;
    case KIND_STATUS:
      handle_status(iter);
      break;
    default:
      break;
  }
}

static void inbox_dropped_callback(AppMessageResult reason, void *context) {
  APP_LOG(APP_LOG_LEVEL_WARNING, "Inbox dropped: %d", (int)reason);
}

static void outbox_failed_callback(DictionaryIterator *iter, AppMessageResult reason,
                                   void *context) {
  APP_LOG(APP_LOG_LEVEL_WARNING, "Outbox failed: %d", (int)reason);
}

// ---------------------------------------------------------------------------
// Touch input
// ---------------------------------------------------------------------------

#define TAP_MAX_MS 480
#define TAP_MOVE_THRESHOLD 8

static void touch_handler(const TouchEvent *event, void *context) {
  if (!s_touch_enabled || !s_connected) {
    return;
  }

  switch (event->type) {
    case TouchEvent_Touchdown:
      s_touch_active = true;
      s_touch_moved = false;
      s_touch_down_ms = now_ms();
      s_touch_start_x = event->x;
      s_touch_start_y = event->y;
      s_pending_path = false;
      path_reset();
      path_add(event->x, event->y);
      send_preview(TOUCH_DOWN, event->x, event->y);
      break;

    case TouchEvent_PositionUpdate: {
      int dx = event->x - s_touch_start_x;
      int dy = event->y - s_touch_start_y;
      if (iabs(dx) + iabs(dy) >= TAP_MOVE_THRESHOLD) {
        s_touch_moved = true;
      }
      path_add(event->x, event->y);
      if (iabs(event->x - s_preview_last_x) + iabs(event->y - s_preview_last_y) >= 3
          && now_ms() - s_preview_last_ms >= 50) {
        send_preview(TOUCH_MOVE, event->x, event->y);
      }
      break;
    }

    case TouchEvent_Liftoff: {
      uint32_t duration = now_ms() - s_touch_down_ms;
      if (duration > 60000) {
        duration = 60000;
      }
      path_add(event->x, event->y);

      if (s_touch_active && !s_touch_moved) {
        // Quick taps and long presses are classified on the watch. Waiting for
        // the phone to compare DOWN/UP arrival times makes a tap look like a
        // long press when BLE/AppMessage is busy with a frame.
        uint8_t action;
        int x = event->x;
        int y = event->y;
        if (duration <= TAP_MAX_MS) {
          action = TOUCH_TAP;
        } else {
          action = TOUCH_LONG;
          x = s_touch_start_x;
          y = s_touch_start_y;
        }
        s_pending_action = action;
        s_pending_up_x = x;
        s_pending_up_y = y;
        s_pending_duration = 0;
        if (!send_touch_ex(action, x, y, 0)) {
          s_pending_touch = true;
          if (!s_touch_retry_timer) {
            s_touch_retry_timer = app_timer_register(120, touch_retry_callback, NULL);
          }
        }
      } else if (s_touch_active) {
        // Replay the complete polyline on the phone in one AppMessage. This
        // preserves circles/S-curves instead of reducing them to a straight
        // first-to-last swipe.
        s_path_duration_ms = (uint16_t)duration;
        if (!send_path()) {
          s_pending_path = true;
          if (!s_path_retry_timer) {
            s_path_retry_timer = app_timer_register(120, path_retry_callback, NULL);
          }
        }
      }
      send_preview(TOUCH_UP, event->x, event->y);
      s_touch_active = false;
      break;
    }
  }
}

// ---------------------------------------------------------------------------
// Buttons
// ---------------------------------------------------------------------------

static void pan_to(int offset) {
  if (!s_have_frame || s_mode != MODE_VIEWPORT || s_max_off <= 0) {
    return;
  }

  int old_offset = s_view_off;
  if (offset < 0) {
    offset = 0;
  }
  if (offset > s_max_off) {
    offset = s_max_off;
  }
  s_view_off = offset;

  if (s_view_off != old_offset) {
    send_pan(s_view_off);
    layer_mark_dirty(s_canvas);
  }
}

static void pan_by(int delta) {
  pan_to(s_view_off + delta);
}

static void up_click_handler(ClickRecognizerRef recognizer, void *context) {
  pan_by(-PAN_STEP);
}

static void down_click_handler(ClickRecognizerRef recognizer, void *context) {
  pan_by(PAN_STEP);
}

static void up_long_click_handler(ClickRecognizerRef recognizer, void *context) {
  APP_LOG(APP_LOG_LEVEL_DEBUG, "long UP: viewport top");
  pan_to(0);
}

static void down_long_click_handler(ClickRecognizerRef recognizer, void *context) {
  APP_LOG(APP_LOG_LEVEL_DEBUG, "long DOWN: viewport bottom");
  pan_to(s_max_off);
}

static void select_click_handler(ClickRecognizerRef recognizer, void *context) {
  APP_LOG(APP_LOG_LEVEL_DEBUG, "SELECT: home");
  if (!s_connected || !s_have_frame) {
    send_hello();
    return;
  }
  send_key(KEY_HOME);
}

static void select_double_click_handler(ClickRecognizerRef recognizer, void *context) {
  if (s_connected) {
    send_key(KEY_RECENTS);
  }
}

static void select_long_click_handler(ClickRecognizerRef recognizer, void *context) {
  APP_LOG(APP_LOG_LEVEL_DEBUG, "long SELECT: toggle mode");
  if (s_connected) {
    send_mode(s_mode == MODE_VIEWPORT ? MODE_FIT : MODE_VIEWPORT);
  }
}

static void back_click_handler(ClickRecognizerRef recognizer, void *context) {
  if (s_connected) {
    send_key(KEY_BACK);
  } else {
    window_stack_pop(true);
  }
}

static void click_config_provider(void *context) {
  window_single_repeating_click_subscribe(BUTTON_ID_UP, 90, up_click_handler);
  window_single_repeating_click_subscribe(BUTTON_ID_DOWN, 90, down_click_handler);
  window_long_click_subscribe(BUTTON_ID_UP, 600, up_long_click_handler, NULL);
  window_long_click_subscribe(BUTTON_ID_DOWN, 600, down_long_click_handler, NULL);

  window_single_click_subscribe(BUTTON_ID_SELECT, select_click_handler);
  window_multi_click_subscribe(BUTTON_ID_SELECT, 2, 2, 300, true,
                               select_double_click_handler);
  window_long_click_subscribe(BUTTON_ID_SELECT, 650, select_long_click_handler, NULL);

  window_single_click_subscribe(BUTTON_ID_BACK, back_click_handler);
}

// ---------------------------------------------------------------------------
// Drawing
// ---------------------------------------------------------------------------

static void draw_centered(GContext *ctx, const char *text, GRect box, GFont font,
                          GTextOverflowMode overflow) {
  graphics_context_set_text_color(ctx, GColorWhite);
  graphics_draw_text(ctx, text, font, box, overflow, GTextAlignmentCenter, NULL);
}

static void draw_splash(GContext *ctx, GRect bounds) {
  int w = bounds.size.w;
  int h = bounds.size.h;

  draw_centered(ctx, "PEBBLE\nMIRROR", GRect(8, 12, w - 16, 66),
                s_font_title, GTextOverflowModeWordWrap);

  const char *status = !s_connected ? "Waiting for phone"
                      : (s_mirroring ? "Mirroring" : "Phone app idle");
  draw_centered(ctx, status, GRect(8, 82, w - 16, 24),
                s_font_body, GTextOverflowModeTrailingEllipsis);

  if (s_status_text[0]) {
    draw_centered(ctx, s_status_text, GRect(8, 106, w - 16, 24),
                  s_font_small, GTextOverflowModeTrailingEllipsis);
  }

  draw_centered(ctx, "Open Pebble Mirror on your phone,\nthen start mirroring.",
                GRect(10, 128, w - 20, 36), s_font_small,
                GTextOverflowModeWordWrap);

  draw_centered(ctx, "UP/DOWN: pan\nhold: top/bottom\nSELECT: home\nhold: mode",
                GRect(8, 164, w - 16, 58), s_font_small,
                GTextOverflowModeWordWrap);

  (void)h;
}

static void draw_overlays(GContext *ctx, GRect bounds) {
  int w = bounds.size.w;
  int h = bounds.size.h;

  // Connection dot: a white square with a black outline is visible on both
  // black and white content. A hollow square means connected but not mirroring.
  GRect dot = GRect(w - 10, 2, 7, 7);
  graphics_context_set_fill_color(ctx, s_connected ? GColorWhite : GColorBlack);
  graphics_fill_rect(ctx, dot, 0, GCornerNone);
  graphics_context_set_stroke_color(ctx, s_connected ? GColorBlack : GColorWhite);
  graphics_context_set_stroke_width(ctx, 1);
  graphics_draw_rect(ctx, dot);
  if (s_connected && !s_mirroring) {
    graphics_context_set_fill_color(ctx, GColorBlack);
    graphics_fill_rect(ctx, GRect(w - 8, 4, 3, 3), 0, GCornerNone);
  }

  // Viewport scrollbar. Only shown when there is something to pan.
  if (s_have_frame && s_mode == MODE_VIEWPORT && s_max_off > 0 && h > 20) {
    int track_y = 14;
    int track_h = h - track_y - 4;
    int thumb_h = (track_h * h) / (h + s_max_off);
    if (thumb_h < 10) {
      thumb_h = 10;
    }
    int thumb_y = track_y + ((track_h - thumb_h) * s_view_off) / s_max_off;

    graphics_context_set_fill_color(ctx, GColorBlack);
    graphics_fill_rect(ctx, GRect(w - 3, track_y, 3, track_h), 0, GCornerNone);
    graphics_context_set_fill_color(ctx, GColorWhite);
    graphics_fill_rect(ctx, GRect(w - 3, thumb_y, 3, thumb_h), 0, GCornerNone);
  }
}

static void canvas_update_proc(Layer *layer, GContext *ctx) {
  GRect bounds = layer_get_bounds(layer);

  graphics_context_set_fill_color(ctx, GColorBlack);
  graphics_fill_rect(ctx, bounds, 0, GCornerNone);

  if (s_have_frame && s_color_mode && s_color_display) {
    graphics_draw_bitmap_in_rect(ctx, s_color_display, GRect(0, 0, s_width, s_height));
  } else if (s_have_frame && s_display) {
    graphics_draw_bitmap_in_rect(ctx, s_display, GRect(0, 0, s_width, s_height));
  } else {
    draw_splash(ctx, bounds);
  }

  draw_overlays(ctx, bounds);
}

// ---------------------------------------------------------------------------
// Timers and lifecycle
// ---------------------------------------------------------------------------

static void timeout_callback(void *data) {
  s_timeout_timer = NULL;

  if (s_connected && now_ms() - s_last_rx_ms > CONNECTION_TIMEOUT_MS) {
    s_connected = false;
    s_mirroring = false;
    if (s_have_frame) {
      reset_to_splash();
    } else {
      layer_mark_dirty(s_canvas);
    }
  }

  // Announce ourselves periodically so a phone app started after the watchapp
  // can discover us, and so the phone can detect when the watchapp closes.
  if (++s_heartbeat_ticks >= 2) {
    s_heartbeat_ticks = 0;
    send_hello();
  }

  s_timeout_timer = app_timer_register(3000, timeout_callback, NULL);
}

static void window_load(Window *window) {
  Layer *root = window_get_root_layer(window);
  GRect bounds = layer_get_bounds(root);

  ensure_bitmaps(bounds.size.w, bounds.size.h);
  ensure_color_bitmap(bounds.size.w, bounds.size.h);

  s_canvas = layer_create(bounds);
  layer_set_update_proc(s_canvas, canvas_update_proc);
  layer_add_child(root, s_canvas);
}

static void window_unload(Window *window) {
  if (s_canvas) {
    layer_destroy(s_canvas);
    s_canvas = NULL;
  }
}

static void window_appear(Window *window) {
#ifdef _PBL_API_EXISTS_touch_service_subscribe
  if (!s_touch_subscribed) {
    touch_service_subscribe(touch_handler, NULL);
    s_touch_subscribed = true;
  }
  s_touch_enabled = true;
#else
  s_touch_enabled = false;
#endif

  send_hello();
  layer_mark_dirty(s_canvas);
}

static void window_disappear(Window *window) {
#ifdef _PBL_API_EXISTS_touch_service_subscribe
  if (s_touch_subscribed) {
    touch_service_unsubscribe();
    s_touch_subscribed = false;
  }
#endif
  s_touch_enabled = false;
}

static void init(void) {
  s_font_title = fonts_get_system_font(FONT_KEY_GOTHIC_28_BOLD);
  s_font_body = fonts_get_system_font(FONT_KEY_GOTHIC_18_BOLD);
  s_font_small = fonts_get_system_font(FONT_KEY_GOTHIC_14);
  s_last_rx_ms = now_ms();
  s_session_id = (uint16_t)(now_ms() & 0xffff);
  if (s_session_id == 0) {
    s_session_id = 1;
  }

  app_message_register_inbox_received(inbox_received_callback);
  app_message_register_inbox_dropped(inbox_dropped_callback);
  app_message_register_outbox_failed(outbox_failed_callback);

  uint32_t inbox = app_message_inbox_size_maximum();
  uint32_t outbox = app_message_outbox_size_maximum();
  AppMessageResult result = app_message_open(inbox, outbox);
  APP_LOG(APP_LOG_LEVEL_INFO, "AppMessage open: %d (inbox=%u outbox=%u)",
          (int)result, (unsigned)inbox, (unsigned)outbox);

  s_window = window_create();
  window_set_background_color(s_window, GColorBlack);
  window_set_click_config_provider(s_window, click_config_provider);
  window_set_window_handlers(s_window, (WindowHandlers) {
    .load = window_load,
    .unload = window_unload,
    .appear = window_appear,
    .disappear = window_disappear,
  });
  window_stack_push(s_window, true);

  s_timeout_timer = app_timer_register(3000, timeout_callback, NULL);
}

static void deinit(void) {
  if (s_timeout_timer) {
    app_timer_cancel(s_timeout_timer);
    s_timeout_timer = NULL;
  }
  if (s_touch_retry_timer) {
    app_timer_cancel(s_touch_retry_timer);
    s_touch_retry_timer = NULL;
  }
#ifdef _PBL_API_EXISTS_touch_service_subscribe
  if (s_touch_subscribed) {
    touch_service_unsubscribe();
    s_touch_subscribed = false;
  }
#endif
  if (s_display) {
    gbitmap_destroy(s_display);
    s_display = NULL;
  }
  if (s_staging) {
    gbitmap_destroy(s_staging);
    s_staging = NULL;
  }
  destroy_color_bitmap();
  window_destroy(s_window);
  s_window = NULL;
}

int main(void) {
  init();
  app_event_loop();
  deinit();
}
