// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0
//
// The Linux window around the shared core (controller/core) and pages, the counterpart of controller/macos and
// controller/windows: it starts ddremote-core, shows its pages and the phone's in WebKitGTK, takes the phone's
// shape while a phone is shown, and does for the pages what only the system can (controller/README.md lists the
// messages). GTK 3 and WebKitGTK 4.1; scripts/build-linux.sh builds it.

#include <gtk/gtk.h>
#include <webkit2/webkit2.h>
#include <jsc/jsc.h>
#include <math.h>
#include <signal.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <unistd.h>

#ifndef DD_VERSION
#define DD_VERSION ""
#endif

#define APP_ID "com.ybblab.ddremote.controller"
#define PLAIN_W 460
#define PLAIN_H 660

typedef struct {
  const char *app_name, *pin, *missing_core, *start_core_failed;
} Strings;

static const Strings ZH = {"DD远程", "窗口置顶", "本应用缺少网络组件。", "无法启动网络组件。"};
static const Strings EN = {"DD-Remote", "Keep on top", "This app is missing its network component.",
                           "Could not start the network component."};

static struct {
  GtkApplication *app;
  GtkWindow *window;
  WebKitWebView *web;
  const Strings *s;
  char *exe_dir, *state_dir, *prefs_file;
  char *shell_url;
  int shell_port, tunnel_port;
  gboolean showing_message, quitting, pinned;
  // The core
  GPid pid;
  int core_in;
  GIOChannel *core_out, *core_err;
  guint out_watch, err_watch, child_watch, restart_timer;
  gboolean received_shell;
  char *startup_error;
  // The phone's shape
  double aspect, bar;
} A;

// ---- preferences the pages set: language

static char *pref_get(const char *key) {
  GKeyFile *f = g_key_file_new();
  char *v = NULL;
  if (g_key_file_load_from_file(f, A.prefs_file, G_KEY_FILE_NONE, NULL)) v = g_key_file_get_string(f, "window", key, NULL);
  g_key_file_unref(f);
  return v ? v : g_strdup("");
}

static void pref_set(const char *key, const char *value) {
  GKeyFile *f = g_key_file_new();
  g_key_file_load_from_file(f, A.prefs_file, G_KEY_FILE_NONE, NULL);
  g_key_file_set_string(f, "window", key, value);
  char *dir = g_path_get_dirname(A.prefs_file);
  g_mkdir_with_parents(dir, 0700);
  g_free(dir);
  g_key_file_save_to_file(f, A.prefs_file, NULL);
  g_key_file_unref(f);
}

static const Strings *strings_for(const char *lang) {
  const char *code = lang && *lang ? lang : g_get_language_names()[0];
  return g_ascii_strncasecmp(code, "zh", 2) == 0 ? &ZH : &EN;
}

// DD-Remote has one light appearance: the light GTK variant and the design/ui.css canvas behind the pages.
static void use_light_appearance(void) {
  g_object_set(gtk_settings_get_default(), "gtk-application-prefer-dark-theme", FALSE, NULL);
  GdkRGBA canvas;
  gdk_rgba_parse(&canvas, "#F5F6F8");
  webkit_web_view_set_background_color(A.web, &canvas);
}

static void apply_language(const char *lang, const char *pref) {
  if (pref) pref_set("language", pref);
  A.s = strings_for(lang);
  if (A.window) gtk_window_set_title(A.window, A.s->app_name);
}

// ---- what the web view shows

static void eval_js(const char *script) {
  webkit_web_view_run_javascript(A.web, script, NULL, NULL, NULL);
}

static void show_shell(void) {
  if (!A.shell_url) return;
  A.tunnel_port = 0;
  A.showing_message = FALSE;
  webkit_web_view_load_uri(A.web, A.shell_url);
}

static void show_text(const char *message) {
  char *escaped = g_markup_escape_text(message ? message : "", -1);
  char *html = g_strdup_printf(
      "<meta name='color-scheme' content='light'>"
      "<body style='margin:0;padding:24px;font:14px/1.5 system-ui,sans-serif;color:#7C8492;background:transparent;"
      "display:grid;place-items:center;text-align:center;height:100vh;box-sizing:border-box'><div>%s</div></body>",
      escaped);
  A.showing_message = TRUE;
  webkit_web_view_load_html(A.web, html, NULL);
  g_free(html);
  g_free(escaped);
}

// ---- the core: a program next to this one; it says where its pages are on stdout, one JSON object per line,
// and exits when its stdin closes.

static void start_core(void);
static gboolean loopback_port(const char *uri, int *port);

static char *json_string(JSCValue *obj, const char *key) {
  if (!obj || !jsc_value_is_object(obj)) return NULL;
  JSCValue *v = jsc_value_object_get_property(obj, key);
  char *s = v && jsc_value_is_string(v) ? jsc_value_to_string(v) : NULL;
  if (v) g_object_unref(v);
  return s;
}

static double json_number(JSCValue *obj, const char *key, double fallback) {
  JSCValue *v = jsc_value_object_get_property(obj, key);
  double d = v && jsc_value_is_number(v) ? jsc_value_to_double(v) : fallback;
  if (v) g_object_unref(v);
  return d;
}

static void core_event(const char *line) {
  JSCContext *ctx = jsc_context_new();
  JSCValue *ev = jsc_value_new_from_json(ctx, line);
  char *type = json_string(ev, "type");
  if (g_strcmp0(type, "shell") == 0) {
    char *url = json_string(ev, "url");
    int port = 0;
    if (url && loopback_port(url, &port)) {
      g_free(A.shell_url);
      A.shell_url = url;
      A.shell_port = port;
      A.received_shell = TRUE;
      url = NULL;
      show_shell();
    }
    g_free(url);
  } else if (g_strcmp0(type, "error") == 0) {
    char *message = json_string(ev, "message");
    if (message && *message) {
      g_free(A.startup_error);
      A.startup_error = g_strdup(message);
    }
    show_text(message);
    g_free(message);
  }
  g_free(type);
  if (ev) g_object_unref(ev);
  g_object_unref(ctx);
}

static gboolean core_output(GIOChannel *ch, GIOCondition cond, gpointer data) {
  (void)data;
  if (cond & G_IO_IN) {
    char *line = NULL;
    gsize len = 0;
    GIOStatus st;
    while ((st = g_io_channel_read_line(ch, &line, &len, NULL, NULL)) == G_IO_STATUS_NORMAL) {
      g_strchomp(line);
      if (*line) core_event(line);
      g_free(line);
      line = NULL;
    }
    g_free(line);
    if (st == G_IO_STATUS_EOF || st == G_IO_STATUS_ERROR) { A.out_watch = 0; return G_SOURCE_REMOVE; }
    return G_SOURCE_CONTINUE;
  }
  A.out_watch = 0;
  return G_SOURCE_REMOVE;
}

static gboolean core_stderr(GIOChannel *ch, GIOCondition cond, gpointer data) {
  (void)data;
  if (cond & G_IO_IN) {
    char *line = NULL;
    gsize len = 0;
    GIOStatus st;
    while ((st = g_io_channel_read_line(ch, &line, &len, NULL, NULL)) == G_IO_STATUS_NORMAL) {
      g_strstrip(line);
      if (*line && !A.startup_error) A.startup_error = g_strdup(line);
      g_free(line);
      line = NULL;
    }
    g_free(line);
    if (st == G_IO_STATUS_EOF || st == G_IO_STATUS_ERROR) { A.err_watch = 0; return G_SOURCE_REMOVE; }
    return G_SOURCE_CONTINUE;
  }
  A.err_watch = 0;
  return G_SOURCE_REMOVE;
}

static gboolean restart_core(gpointer data) {
  (void)data;
  A.restart_timer = 0;
  if (!A.quitting) start_core();
  return G_SOURCE_REMOVE;
}

static void core_exited(GPid pid, gint status, gpointer data) {
  (void)data;
  g_spawn_close_pid(pid);
  A.child_watch = 0;
  A.pid = 0;
  if (A.quitting) return;
  if (!A.received_shell) {
    if (!A.showing_message) {
      char *msg = A.startup_error
        ? g_strdup_printf("%s\n\n%s", A.s->start_core_failed, A.startup_error)
        : g_strdup_printf("%s (exit %d)", A.s->start_core_failed, WIFEXITED(status) ? WEXITSTATUS(status) : status);
      show_text(msg);
      g_free(msg);
    }
    return;
  }
  // Signing out or restarting ends a running core; start it again cleanly.
  A.restart_timer = g_timeout_add(500, restart_core, NULL);
}

static void stop_core(void) {
  if (A.restart_timer) { g_source_remove(A.restart_timer); A.restart_timer = 0; }
  if (A.child_watch) { g_source_remove(A.child_watch); A.child_watch = 0; }
  if (A.out_watch) { g_source_remove(A.out_watch); A.out_watch = 0; }
  if (A.err_watch) { g_source_remove(A.err_watch); A.err_watch = 0; }
  if (A.core_out) { g_io_channel_unref(A.core_out); A.core_out = NULL; }
  if (A.core_err) { g_io_channel_unref(A.core_err); A.core_err = NULL; }
  if (A.core_in >= 0) { close(A.core_in); A.core_in = -1; } // the core exits when its stdin closes
  if (A.pid > 0) {
    for (int i = 0; i < 40 && waitpid(A.pid, NULL, WNOHANG) == 0; i++) g_usleep(25000);
    if (waitpid(A.pid, NULL, WNOHANG) == 0) { kill(A.pid, SIGKILL); waitpid(A.pid, NULL, 0); }
    g_spawn_close_pid(A.pid);
    A.pid = 0;
  }
}

// The core also ends if this window is killed outright.
static void core_child_setup(gpointer data) {
  (void)data;
  prctl(PR_SET_PDEATHSIG, SIGTERM);
}

static void start_core(void) {
  stop_core();
  A.received_shell = FALSE;
  A.shell_port = 0;
  A.tunnel_port = 0;
  g_clear_pointer(&A.startup_error, g_free);
  char *exe = g_build_filename(A.exe_dir, "ddremote-core", NULL);
  if (!g_file_test(exe, G_FILE_TEST_IS_EXECUTABLE)) {
    show_text(A.s->missing_core);
    g_free(exe);
    return;
  }
  g_mkdir_with_parents(A.state_dir, 0700);
  char *licenses = g_build_filename(A.exe_dir, "licenses", NULL);
  char *argv[] = {exe, "-dir", A.state_dir, "-version", DD_VERSION, "-licenses-dir", licenses, NULL};
  int out_fd = -1, err_fd = -1;
  GError *err = NULL;
  if (!g_spawn_async_with_pipes(NULL, argv, NULL, G_SPAWN_DO_NOT_REAP_CHILD,
                                core_child_setup, NULL, &A.pid, &A.core_in, &out_fd, &err_fd, &err)) {
    show_text(A.s->start_core_failed);
    g_clear_error(&err);
  } else {
    A.core_out = g_io_channel_unix_new(out_fd);
    g_io_channel_set_encoding(A.core_out, NULL, NULL);
    g_io_channel_set_close_on_unref(A.core_out, TRUE);
    g_io_channel_set_flags(A.core_out, G_IO_FLAG_NONBLOCK, NULL);
    A.out_watch = g_io_add_watch(A.core_out, G_IO_IN | G_IO_HUP | G_IO_ERR, core_output, NULL);
    A.core_err = g_io_channel_unix_new(err_fd);
    g_io_channel_set_encoding(A.core_err, NULL, NULL);
    g_io_channel_set_close_on_unref(A.core_err, TRUE);
    g_io_channel_set_flags(A.core_err, G_IO_FLAG_NONBLOCK, NULL);
    A.err_watch = g_io_add_watch(A.core_err, G_IO_IN | G_IO_HUP | G_IO_ERR, core_stderr, NULL);
    A.child_watch = g_child_watch_add(A.pid, core_exited, NULL);
  }
  g_free(licenses);
  g_free(exe);
}

// ---- what may load: the core's pages in the window, and in its frame only the loopback tunnels the core opens

static gboolean loopback_port(const char *uri, int *port) {
  if (!uri) return FALSE;
  GUri *parsed = g_uri_parse(uri, G_URI_FLAGS_NONE, NULL);
  if (!parsed) return FALSE;
  int parsed_port = g_uri_get_port(parsed);
  gboolean ok = g_strcmp0(g_uri_get_scheme(parsed), "http") == 0
    && g_strcmp0(g_uri_get_host(parsed), "127.0.0.1") == 0
    && !g_uri_get_userinfo(parsed) && parsed_port > 0 && parsed_port <= 65535;
  if (ok) *port = parsed_port;
  g_uri_unref(parsed);
  return ok;
}

static gboolean allowed_uri(const char *uri) {
  int port = 0;
  if (g_strcmp0(uri, "about:blank") == 0 || g_strcmp0(uri, "about:srcdoc") == 0) return TRUE;
  if (!loopback_port(uri, &port)) return FALSE;
  return port == A.shell_port || port == A.tunnel_port;
}

static gboolean is_shell(const char *uri) {
  int port = 0;
  return loopback_port(uri, &port) && port == A.shell_port;
}

static gboolean camera_permission(WebKitWebView *web, WebKitPermissionRequest *request, gpointer data) {
  (void)data;
  if (!WEBKIT_IS_USER_MEDIA_PERMISSION_REQUEST(request)) return FALSE;
  WebKitUserMediaPermissionRequest *media = WEBKIT_USER_MEDIA_PERMISSION_REQUEST(request);
  // Deny webcam access whenever a phone tunnel iframe is active so an embedded phone page cannot use the camera.
  if (A.tunnel_port == 0 && is_shell(webkit_web_view_get_uri(web)) &&
      webkit_user_media_permission_is_for_video_device(media) &&
      !webkit_user_media_permission_is_for_audio_device(media))
    webkit_permission_request_allow(request);
  else
    webkit_permission_request_deny(request);
  return TRUE;
}

static gboolean decide_policy(WebKitWebView *web, WebKitPolicyDecision *decision, WebKitPolicyDecisionType type, gpointer data) {
  (void)web; (void)data;
  if (type == WEBKIT_POLICY_DECISION_TYPE_NEW_WINDOW_ACTION) {
    webkit_policy_decision_ignore(decision);
    return TRUE;
  }
  if (type == WEBKIT_POLICY_DECISION_TYPE_RESPONSE) {
    if (!webkit_response_policy_decision_is_mime_type_supported(WEBKIT_RESPONSE_POLICY_DECISION(decision))) {
      webkit_policy_decision_ignore(decision);
      return TRUE;
    }
    return FALSE;
  }
  if (type != WEBKIT_POLICY_DECISION_TYPE_NAVIGATION_ACTION) return FALSE;
  WebKitNavigationAction *action = webkit_navigation_policy_decision_get_navigation_action(WEBKIT_NAVIGATION_POLICY_DECISION(decision));
  const char *uri = webkit_uri_request_get_uri(webkit_navigation_action_get_request(action));
  if (allowed_uri(uri)) webkit_policy_decision_use(decision);
  else webkit_policy_decision_ignore(decision);
  return TRUE;
}

static gboolean load_failed(WebKitWebView *web, WebKitLoadEvent ev, char *uri, GError *error, gpointer data) {
  (void)web; (void)ev; (void)data;
  if (error && (g_error_matches(error, WEBKIT_NETWORK_ERROR, WEBKIT_NETWORK_ERROR_CANCELLED) ||
                g_error_matches(error, WEBKIT_POLICY_ERROR, WEBKIT_POLICY_ERROR_FRAME_LOAD_INTERRUPTED_BY_POLICY_CHANGE)))
    return FALSE;
  // A phone that went away: back to the list, which says why.
  if (!A.showing_message && !is_shell(uri) && g_strcmp0(uri, "about:blank") != 0) show_shell();
  return FALSE;
}

static void web_process_terminated(WebKitWebView *web, WebKitWebProcessTerminationReason reason, gpointer data) {
  (void)web; (void)reason; (void)data;
  if (!A.quitting && !A.showing_message) show_shell();
}

static gboolean allowed_external(const char *uri) {
  if (!uri || !g_str_has_prefix(uri, "https://")) return FALSE;
  GUri *u = g_uri_parse(uri, G_URI_FLAGS_NONE, NULL);
  if (!u) return FALSE;
  if (g_uri_get_userinfo(u) != NULL) { g_uri_unref(u); return FALSE; }
  int port = g_uri_get_port(u);
  if (port != -1 && port != 443) { g_uri_unref(u); return FALSE; }
  char *host = g_ascii_strdown(g_uri_get_host(u) ? g_uri_get_host(u) : "", -1);
  const char *path = g_uri_get_path(u);
  char *lower_uri = g_ascii_strdown(uri, -1);
  gboolean has_traversal = strstr(lower_uri, "/..") != NULL || strstr(lower_uri, "%2e") != NULL;
  gboolean ok = g_strcmp0(host, "dd-remote.ybblab.com") == 0 ||
                (g_strcmp0(host, "github.com") == 0 && !has_traversal &&
                 (g_strcmp0(path, "/ybblab/DD-Remote") == 0 || g_str_has_prefix(path, "/ybblab/DD-Remote/"))) ||
                g_strcmp0(host, "login.tailscale.com") == 0 || g_str_has_suffix(host, ".tailscale.com");
  g_free(lower_uri);
  g_free(host);
  g_uri_unref(u);
  return ok;
}

// ---- the phone's shape: the picture's aspect ratio, with the page's bar under it as a fixed base height

static void fit_window(double width, double height, double bar) {
  if (!isfinite(width) || !isfinite(height) || !isfinite(bar) || !(width > 0) || !(height > 0) || bar < 0 || bar > 1024) return;
  double aspect = width / height;
  if (!isfinite(aspect) || aspect <= 0.1 || aspect > 10.0) return;
  gboolean turned = A.aspect == 0 || (A.aspect > 1) != (aspect > 1);
  gboolean same_aspect = A.aspect != 0 && fabs(A.aspect - aspect) < 0.001;
  if (same_aspect && bar == A.bar) return;
  double previous_bar = A.bar;
  A.aspect = aspect;
  A.bar = bar;
  GdkGeometry g = {0};
  g.base_width = 0;
  g.base_height = (int)bar;
  g.min_aspect = g.max_aspect = aspect;
  g.min_width = (int)fmax(180 * aspect, 238);
  g.min_height = (int)(g.min_width / aspect + bar);
  gtk_window_set_geometry_hints(A.window, NULL, &g, GDK_HINT_ASPECT | GDK_HINT_BASE_SIZE | GDK_HINT_MIN_SIZE);
  GdkWindow *gw = gtk_widget_get_window(GTK_WIDGET(A.window));
  if (!gw || (gdk_window_get_state(gw) & (GDK_WINDOW_STATE_FULLSCREEN | GDK_WINDOW_STATE_MAXIMIZED)) != 0)
    return;
  GdkRectangle area = {0, 0, 1280, 800};
  GdkMonitor *monitor = gdk_display_get_monitor_at_window(gdk_display_get_default(), gw);
  if (monitor) gdk_monitor_get_workarea(monitor, &area);
  int w, h;
  gtk_window_get_size(A.window, &w, &h);
  double min_pic = fmax(180.0, g.min_width / aspect);
  double max = fmax(min_pic, fmin(area.height - 40 - bar, area.width / aspect));
  double preferred = fmax(min_pic, same_aspect ? w / aspect : h - previous_bar);
  double picture = turned ? fmax(min_pic, max * 0.94) : fmin(preferred, max);
  gtk_window_resize(A.window, (int)(picture * aspect), (int)(picture + bar));
}

/// Back to an ordinary window for the app's own pages.
static void release_shape(void) {
  if (A.aspect == 0) return;
  A.aspect = 0;
  GdkGeometry g = {0};
  g.min_width = 300;
  g.min_height = 380;
  gtk_window_set_geometry_hints(A.window, NULL, &g, GDK_HINT_MIN_SIZE);
  GdkWindow *gw = gtk_widget_get_window(GTK_WIDGET(A.window));
  if (gw && (gdk_window_get_state(gw) & (GDK_WINDOW_STATE_FULLSCREEN | GDK_WINDOW_STATE_MAXIMIZED)) != 0) return;
  gtk_window_resize(A.window, PLAIN_W, PLAIN_H);
}

// ---- the pages' messages

static void page_message(WebKitUserContentManager *manager, WebKitJavascriptResult *result, gpointer data) {
  (void)manager; (void)data;
  // The handler lives in an isolated world and its relay runs only in the top frame.
  if (!is_shell(webkit_web_view_get_uri(A.web))) return;
  JSCValue *m = webkit_javascript_result_get_js_value(result);
  if (!jsc_value_is_object(m)) return;
  char *type = json_string(m, "type");
  if (!type) return;
  if (strcmp(type, "tunnel") == 0) {
    double port = json_number(m, "port", 0);
    A.tunnel_port = 0;
    if (port >= 1024 && port <= 65535 && port != A.shell_port && floor(port) == port) {
      A.tunnel_port = (int)port;
      char *script = g_strdup_printf("window.ddTunnelReady?.(%d)", A.tunnel_port);
      eval_js(script);
      g_free(script);
    }
  } else if (strcmp(type, "screen") == 0) {
    fit_window(json_number(m, "width", 0), json_number(m, "height", 0), fmin(fmax(json_number(m, "bar", 44), 0), 120));
  } else if (strcmp(type, "pair") == 0 || strcmp(type, "plain") == 0) {
    release_shape();
  } else if (strcmp(type, "phones") == 0) {
    show_shell();
  } else if (strcmp(type, "language") == 0) {
    char *lang = json_string(m, "lang"), *pref = json_string(m, "pref");
    apply_language(lang, pref);
    g_free(lang);
    g_free(pref);
  } else if (strcmp(type, "open") == 0) {
    char *url = json_string(m, "url");
    if (allowed_external(url)) gtk_show_uri_on_window(A.window, url, GDK_CURRENT_TIME, NULL);
    g_free(url);
  } else if (strcmp(type, "open_update") == 0) {
    char *name = json_string(m, "name");
    if (name && g_regex_match_simple("\\ADD-Remote-Controller-[0-9]+\\.[0-9]+\\.[0-9]+-linux-(x86_64|aarch64)\\.tar\\.gz\\z", name, 0, 0)) {
      char *dir = g_build_filename(A.state_dir, "updates", NULL);
      char *file = g_build_filename(dir, name, NULL);
      char *uri = g_filename_to_uri(dir, NULL, NULL);
      gboolean opened = uri && g_file_test(file, G_FILE_TEST_IS_REGULAR) && gtk_show_uri_on_window(A.window, uri, GDK_CURRENT_TIME, NULL);
      eval_js(opened ? "window.ddUpdateOpened?.('opened')" : "window.ddUpdateOpened?.('open_failed')");
      g_free(uri);
      g_free(file);
      g_free(dir);
    }
    g_free(name);
  } else if (strcmp(type, "copy") == 0) {
    char *text = json_string(m, "text");
    if (text && g_utf8_strlen(text, -1) <= 8192) gtk_clipboard_set_text(gtk_clipboard_get(GDK_SELECTION_CLIPBOARD), text, -1);
    g_free(text);
  }
  g_free(type);
}

// ---- the window's own shortcuts, as on the Mac's menu (with Ctrl)

static void act_pin(GSimpleAction *a, GVariant *p, gpointer d) {
  (void)a; (void)p; (void)d;
  A.pinned = !A.pinned;
  gtk_window_set_keep_above(A.window, A.pinned);
}

static void phones_shown(GObject *web, GAsyncResult *res, gpointer data) {
  (void)data;
  WebKitJavascriptResult *r = webkit_web_view_run_javascript_finish(WEBKIT_WEB_VIEW(web), res, NULL);
  gboolean ok = r && jsc_value_to_boolean(webkit_javascript_result_get_js_value(r));
  if (r) webkit_javascript_result_unref(r);
  if (!ok) show_shell();
}

static void act_phones(GSimpleAction *a, GVariant *p, gpointer d) {
  (void)a; (void)p; (void)d;
  // The page goes back to its list itself; loading it again would reopen the last phone.
  webkit_web_view_run_javascript(A.web, "window.ddShowPhones ? (window.ddShowPhones(), true) : false", NULL, phones_shown, NULL);
}

static void act_settings(GSimpleAction *a, GVariant *p, gpointer d) {
  (void)a; (void)p; (void)d;
  eval_js("window.ddOpenSettings && window.ddOpenSettings()");
}

static void act_reload(GSimpleAction *a, GVariant *p, gpointer d) {
  (void)a; (void)p; (void)d;
  webkit_web_view_reload(A.web);
}

static void act_fullscreen(GSimpleAction *a, GVariant *p, gpointer d) {
  (void)a; (void)p; (void)d;
  GdkWindow *gw = gtk_widget_get_window(GTK_WIDGET(A.window));
  if (!gw) return;
  GdkWindowState st = gdk_window_get_state(gw);
  if (st & GDK_WINDOW_STATE_FULLSCREEN) gtk_window_unfullscreen(A.window);
  else gtk_window_fullscreen(A.window);
}

static gboolean context_menu(WebKitWebView *w, WebKitContextMenu *m, GdkEvent *e, WebKitHitTestResult *h, gpointer d) {
  (void)w; (void)m; (void)e; (void)h; (void)d;
  return TRUE; // right-click is the phone's Back
}

static void activate(GtkApplication *app, gpointer data) {
  (void)data;
  if (A.window) { gtk_window_present(A.window); return; }
  A.window = GTK_WINDOW(gtk_application_window_new(app));
  gtk_window_set_title(A.window, A.s->app_name);
  gtk_window_set_icon_name(A.window, APP_ID);
  gtk_window_set_default_size(A.window, PLAIN_W, PLAIN_H);
  GdkGeometry g = {.min_width = 300, .min_height = 380};
  gtk_window_set_geometry_hints(A.window, NULL, &g, GDK_HINT_MIN_SIZE);

  char *data_dir = g_build_filename(g_get_user_data_dir(), "DDRemote", "webview", NULL);
  char *cache_dir = g_build_filename(g_get_user_cache_dir(), "DDRemote", "webview", NULL);
  WebKitWebsiteDataManager *store = webkit_website_data_manager_new("base-data-directory", data_dir, "base-cache-directory", cache_dir, NULL);
  WebKitWebContext *context = webkit_web_context_new_with_website_data_manager(store);
  WebKitUserContentManager *content = webkit_user_content_manager_new();
  const char *world = "DDRemoteShell";
  const char *relay =
    "const enable = () => document.documentElement.setAttribute('data-ddremote-linux', '');"
    "if (document.documentElement) enable();"
    "else new MutationObserver((_, observer) => {"
    "  if (document.documentElement) { enable(); observer.disconnect(); }"
    "}).observe(document, { childList: true });"
    "document.addEventListener('ddremote-shell', event => {"
    "  if (event.target !== document || typeof event.detail !== 'string') return;"
    "  try { window.webkit.messageHandlers.ddremote.postMessage(JSON.parse(event.detail)); } catch (_) {}"
    "});";
  g_signal_connect(content, "script-message-received::ddremote", G_CALLBACK(page_message), NULL);
  webkit_user_content_manager_register_script_message_handler_in_world(content, "ddremote", world);
  WebKitUserScript *script = webkit_user_script_new_for_world(relay, WEBKIT_USER_CONTENT_INJECT_TOP_FRAME,
    WEBKIT_USER_SCRIPT_INJECT_AT_DOCUMENT_START, world, NULL, NULL);
  webkit_user_content_manager_add_script(content, script);
  webkit_user_script_unref(script);
  A.web = WEBKIT_WEB_VIEW(g_object_new(WEBKIT_TYPE_WEB_VIEW, "web-context", context, "user-content-manager", content, NULL));
  WebKitSettings *settings = webkit_web_view_get_settings(A.web);
  webkit_settings_set_enable_developer_extras(settings, FALSE);
  webkit_settings_set_enable_webrtc(settings, TRUE);
  webkit_settings_set_enable_media_stream(settings, TRUE);
  webkit_settings_set_media_playback_requires_user_gesture(settings, FALSE);
  webkit_settings_set_enable_fullscreen(settings, TRUE);
  webkit_settings_set_javascript_can_open_windows_automatically(settings, FALSE);
  g_signal_connect(A.web, "decide-policy", G_CALLBACK(decide_policy), NULL);
  g_signal_connect(A.web, "permission-request", G_CALLBACK(camera_permission), NULL);
  g_signal_connect(A.web, "load-failed", G_CALLBACK(load_failed), NULL);
  g_signal_connect(A.web, "web-process-terminated", G_CALLBACK(web_process_terminated), NULL);
  g_signal_connect(A.web, "context-menu", G_CALLBACK(context_menu), NULL);
  gtk_container_add(GTK_CONTAINER(A.window), GTK_WIDGET(A.web));
  g_free(data_dir);
  g_free(cache_dir);
  g_object_unref(context);
  g_object_unref(content);
  g_object_unref(store);

  use_light_appearance();
  gtk_widget_show_all(GTK_WIDGET(A.window));
  start_core();
}

static void shutdown_app(GApplication *app, gpointer data) {
  (void)app; (void)data;
  A.quitting = TRUE;
  stop_core();
}

int main(int argc, char **argv) {
  A.core_in = -1;
  char *exe = g_file_read_link("/proc/self/exe", NULL);
  A.exe_dir = exe ? g_path_get_dirname(exe) : g_strdup(".");
  g_free(exe);
  A.state_dir = g_build_filename(g_get_user_data_dir(), "DDRemote", "tailnet", NULL);
  A.prefs_file = g_build_filename(g_get_user_config_dir(), "DDRemote", "window.ini", NULL);
  char *lang = pref_get("language");
  A.s = strings_for(lang);
  g_free(lang);
  g_set_application_name(A.s->app_name);

  // One window per user: a second launch brings the first one forward.
  A.app = gtk_application_new(APP_ID, G_APPLICATION_DEFAULT_FLAGS);
  static const GActionEntry win_actions[] = {
      {"pin", act_pin, NULL, NULL, NULL, {0}},           {"phones", act_phones, NULL, NULL, NULL, {0}},
      {"settings", act_settings, NULL, NULL, NULL, {0}}, {"reload", act_reload, NULL, NULL, NULL, {0}},
      {"fullscreen", act_fullscreen, NULL, NULL, NULL, {0}},
  };
  g_action_map_add_action_entries(G_ACTION_MAP(A.app), win_actions, G_N_ELEMENTS(win_actions), NULL);
  const char *pin[] = {"<Control><Shift>p", NULL}, *phones[] = {"<Control>bracketleft", NULL},
             *prefs[] = {"<Control>comma", NULL}, *reload[] = {"<Control>r", "F5", NULL}, *full[] = {"F11", NULL};
  gtk_application_set_accels_for_action(A.app, "app.pin", pin);
  gtk_application_set_accels_for_action(A.app, "app.phones", phones);
  gtk_application_set_accels_for_action(A.app, "app.settings", prefs);
  gtk_application_set_accels_for_action(A.app, "app.reload", reload);
  gtk_application_set_accels_for_action(A.app, "app.fullscreen", full);
  g_signal_connect(A.app, "activate", G_CALLBACK(activate), NULL);
  g_signal_connect(A.app, "shutdown", G_CALLBACK(shutdown_app), NULL);
  int status = g_application_run(G_APPLICATION(A.app), argc, argv);
  g_object_unref(A.app);
  return status;
}
