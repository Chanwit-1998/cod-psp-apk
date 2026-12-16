#include <jni.h>
#include <dlfcn.h>
#include <android/log.h>
#include <GLES3/gl3.h>
#include <EGL/egl.h>

#include <atomic>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#include <time.h>
#include "libretro.h"

#define LOG_TAG "CodPspNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static void *g_core_handle = nullptr;

static void (*p_retro_init)(void) = nullptr;
static void (*p_retro_deinit)(void) = nullptr;
static void (*p_retro_set_environment)(retro_environment_t) = nullptr;
static void (*p_retro_set_video_refresh)(retro_video_refresh_t) = nullptr;
static void (*p_retro_set_audio_sample)(retro_audio_sample_t) = nullptr;
static void (*p_retro_set_audio_sample_batch)(retro_audio_sample_batch_t) = nullptr;
static void (*p_retro_set_input_poll)(retro_input_poll_t) = nullptr;
static void (*p_retro_set_input_state)(retro_input_state_t) = nullptr;
static void (*p_retro_set_controller_port_device)(unsigned, unsigned) = nullptr;
static void (*p_retro_run)(void) = nullptr;
static bool (*p_retro_load_game)(const struct retro_game_info *) = nullptr;
static void (*p_retro_unload_game)(void) = nullptr;

static std::string g_system_dir;
static std::string g_save_dir;
static struct retro_hw_render_callback g_hw_render = {};
static bool g_hw_render_set = false;
static bool g_hw_context_ready = false;

static GLuint g_fbo = 0;
static GLuint g_fbo_tex = 0;
static GLuint g_fbo_rbo = 0;
static unsigned g_fbo_w = 960;
static unsigned g_fbo_h = 544;
static unsigned g_view_w = 1920;
static unsigned g_view_h = 1080;

static GLuint g_quad_prog = 0;
static GLuint g_quad_vao = 0;
static GLuint g_quad_vbo = 0;
static GLint g_quad_tex_loc = -1;
static GLint g_quad_uv_loc = -1;

static std::atomic<uint32_t> g_joypad_mask{0};
static std::atomic<int16_t> g_analog_lx{0};
static std::atomic<int16_t> g_analog_ly{0};
static std::atomic<int16_t> g_analog_rx{0};
static std::atomic<int16_t> g_analog_ry{0};

static JavaVM *g_jvm = nullptr;
static jobject g_callback_obj = nullptr;
static jmethodID g_on_audio_mid = nullptr;
static jshortArray g_audio_jarray = nullptr;
static constexpr size_t AUDIO_BUF_SHORTS = 16384;
static std::vector<int16_t> g_audio_accum;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

static void core_log(enum retro_log_level level, const char *fmt, ...) {
    if (level < RETRO_LOG_WARN) return;
    char buf[512];
    va_list args;
    va_start(args, fmt);
    vsnprintf(buf, sizeof(buf), fmt, args);
    va_end(args);
    __android_log_print(ANDROID_LOG_WARN, "PPSSPP_CORE", "%s", buf);
}

static uintptr_t get_current_framebuffer(void) {
    return (uintptr_t)g_fbo;
}

static retro_proc_address_t get_proc_address(const char *sym) {
    return (retro_proc_address_t)eglGetProcAddress(sym);
}

static GLuint compile_shader(GLenum type, const char *src) {
    GLuint s = glCreateShader(type);
    glShaderSource(s, 1, &src, nullptr);
    glCompileShader(s);
    return s;
}

static void init_quad_renderer() {
    if (g_quad_prog) return;
    const char *vsrc =
        "#version 300 es\n"
        "layout(location=0) in vec2 aPos;\n"
        "layout(location=1) in vec2 aUv;\n"
        "uniform vec2 uUvScale;\n"
        "out vec2 vUv;\n"
        "void main() {\n"
        "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
        "  vUv = aUv * uUvScale;\n"
        "}\n";
    const char *fsrc =
        "#version 300 es\n"
        "precision mediump float;\n"
        "in vec2 vUv;\n"
        "uniform sampler2D uTex;\n"
        "out vec4 fragColor;\n"
        "void main() {\n"
        "  fragColor = texture(uTex, vUv);\n"
        "}\n";

    GLuint vs = compile_shader(GL_VERTEX_SHADER, vsrc);
    GLuint fs = compile_shader(GL_FRAGMENT_SHADER, fsrc);
    g_quad_prog = glCreateProgram();
    glAttachShader(g_quad_prog, vs);
    glAttachShader(g_quad_prog, fs);
    glLinkProgram(g_quad_prog);
    glDeleteShader(vs);
    glDeleteShader(fs);

    g_quad_tex_loc = glGetUniformLocation(g_quad_prog, "uTex");
    g_quad_uv_loc = glGetUniformLocation(g_quad_prog, "uUvScale");

    const float verts[] = {
        -1.f, -1.f, 0.f, 0.f,
         1.f, -1.f, 1.f, 0.f,
        -1.f,  1.f, 0.f, 1.f,
         1.f,  1.f, 1.f, 1.f
    };
    glGenVertexArrays(1, &g_quad_vao);
    glBindVertexArray(g_quad_vao);
    glGenBuffers(1, &g_quad_vbo);
    glBindBuffer(GL_ARRAY_BUFFER, g_quad_vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof(verts), verts, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), (void *)0);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), (void *)(2 * sizeof(float)));
    glBindVertexArray(0);
}

static void ensure_fbo(unsigned w, unsigned h) {
    if (w == 0) w = 960;
    if (h == 0) h = 544;
    if (g_fbo != 0 && g_fbo_w == w && g_fbo_h == h) return;

    if (g_fbo) glDeleteFramebuffers(1, &g_fbo);
    if (g_fbo_tex) glDeleteTextures(1, &g_fbo_tex);
    if (g_fbo_rbo) glDeleteRenderbuffers(1, &g_fbo_rbo);

    g_fbo_w = w;
    g_fbo_h = h;

    glGenFramebuffers(1, &g_fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, g_fbo);

    glGenTextures(1, &g_fbo_tex);
    glBindTexture(GL_TEXTURE_2D, g_fbo_tex);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, (GLsizei)w, (GLsizei)h, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, g_fbo_tex, 0);

    glGenRenderbuffers(1, &g_fbo_rbo);
    glBindRenderbuffer(GL_RENDERBUFFER, g_fbo_rbo);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH24_STENCIL8, (GLsizei)w, (GLsizei)h);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, g_fbo_rbo);

    glBindFramebuffer(GL_FRAMEBUFFER, 0);
}

static bool env_cb(unsigned cmd, void *data) {
    switch (cmd) {
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY:
            *(const char **)data = g_system_dir.c_str();
            return true;
        case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY:
        case RETRO_ENVIRONMENT_GET_CORE_ASSETS_DIRECTORY:
            *(const char **)data = g_save_dir.c_str();
            return true;
        case RETRO_ENVIRONMENT_GET_CAN_DUPE:
            *(bool *)data = true;
            return true;
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT: {
            auto fmt = *(enum retro_pixel_format *)data;
            return (fmt == RETRO_PIXEL_FORMAT_XRGB8888 || fmt == RETRO_PIXEL_FORMAT_RGB565);
        }
        case RETRO_ENVIRONMENT_GET_PREFERRED_HW_RENDER:
            *(unsigned *)data = RETRO_HW_CONTEXT_OPENGLES3;
            return true;
        case RETRO_ENVIRONMENT_SET_HW_RENDER: {
            auto *cb = (struct retro_hw_render_callback *)data;
            cb->get_current_framebuffer = get_current_framebuffer;
            cb->get_proc_address = get_proc_address;
            g_hw_render = *cb;
            g_hw_render_set = true;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_LOG_INTERFACE: {
            auto *log_cb = (struct retro_log_callback *)data;
            log_cb->log = core_log;
            return true;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE: {
            auto *var = (struct retro_variable *)data;
            if (!var || !var->key) return false;
            const char *k = var->key;
            if (strcmp(k, "ppsspp_cpu_core") == 0) { var->value = "JIT"; return true; }
            if (strcmp(k, "ppsspp_internal_resolution") == 0) { var->value = "960x544"; return true; }
            if (strcmp(k, "ppsspp_fast_memory") == 0) { var->value = "enabled"; return true; }
            if (strcmp(k, "ppsspp_ignore_bad_memory_access") == 0) { var->value = "enabled"; return true; }
            if (strcmp(k, "ppsspp_gpu_hardware_transform") == 0) { var->value = "enabled"; return true; }
            if (strcmp(k, "ppsspp_vertex_cache") == 0) { var->value = "enabled"; return true; }
            if (strcmp(k, "ppsspp_lazy_texture_caching") == 0) { var->value = "enabled"; return true; }
            if (strcmp(k, "ppsspp_retain_changed_textures") == 0) { var->value = "enabled"; return true; }
            if (strcmp(k, "ppsspp_block_transfer_gpu") == 0) { var->value = "enabled"; return true; }
            if (strcmp(k, "ppsspp_disable_slow_framebuffer_effects") == 0) { var->value = "enabled"; return true; }
            if (strcmp(k, "ppsspp_spline_quality") == 0) { var->value = "Low"; return true; }
            if (strcmp(k, "ppsspp_unsafe_func_replacements") == 0) { var->value = "enabled"; return true; }
            if (strcmp(k, "ppsspp_io_timing_method") == 0) { var->value = "Fast"; return true; }
            if (strcmp(k, "ppsspp_separate_io_thread") == 0) { var->value = "enabled"; return true; }
            if (strcmp(k, "ppsspp_rendering_mode") == 0) { var->value = "Buffered"; return true; }
            if (strcmp(k, "ppsspp_texture_scaling_level") == 0) { var->value = "Off"; return true; }
            if (strcmp(k, "ppsspp_texture_anisotropic_filtering") == 0) { var->value = "Off"; return true; }
            if (strcmp(k, "ppsspp_texture_deposterize") == 0) { var->value = "disabled"; return true; }
            if (strcmp(k, "ppsspp_lower_resolution_for_effects") == 0) { var->value = "Balanced"; return true; }
            if (strcmp(k, "ppsspp_frameskip") == 0) { var->value = "1"; return true; }
            if (strcmp(k, "ppsspp_auto_frameskip") == 0) { var->value = "enabled"; return true; }
            if (strcmp(k, "ppsspp_inflight_frames") == 0) { var->value = "Up to 2"; return true; }
            if (strcmp(k, "ppsspp_language") == 0) { var->value = "Automatic"; return true; }
            return false;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE:
            *(bool *)data = false;
            return true;
        case RETRO_ENVIRONMENT_GET_LANGUAGE:
            *(unsigned *)data = 0;
            return true;
        case RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS:
        case RETRO_ENVIRONMENT_SET_VARIABLES:
        case RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO:
        case RETRO_ENVIRONMENT_SET_PERFORMANCE_LEVEL:
            return true;
        default:
            return false;
    }
}

static void video_refresh_cb(const void *data, unsigned width, unsigned height, size_t) {
    if (data == RETRO_HW_FRAME_BUFFER_VALID && width > 0 && height > 0) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, (GLsizei)g_view_w, (GLsizei)g_view_h);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_STENCIL_TEST);
        glDisable(GL_SCISSOR_TEST);
        glDisable(GL_CULL_FACE);
        glDisable(GL_BLEND);

        glUseProgram(g_quad_prog);
        glBindVertexArray(g_quad_vao);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(GL_TEXTURE_2D, g_fbo_tex);
        glUniform1i(g_quad_tex_loc, 0);
        glUniform2f(g_quad_uv_loc, (float)width / (float)g_fbo_w, (float)height / (float)g_fbo_h);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        glBindVertexArray(0);
    }
}

static void audio_sample_cb(int16_t, int16_t) {}

static size_t audio_batch_cb(const int16_t *data, size_t frames) {
    if (frames > 0 && g_audio_accum.size() + frames * 2 <= AUDIO_BUF_SHORTS) {
        g_audio_accum.insert(g_audio_accum.end(), data, data + frames * 2);
    }
    return frames;
}

static void flush_audio() {
    if (g_audio_accum.empty() || !g_jvm || !g_callback_obj || !g_on_audio_mid || !g_audio_jarray) {
        g_audio_accum.clear();
        return;
    }
    JNIEnv *env = nullptr;
    bool attached = false;
    if (g_jvm->GetEnv((void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) == JNI_OK) {
            attached = true;
        } else {
            g_audio_accum.clear();
            return;
        }
    }
    jsize count = (jsize)g_audio_accum.size();
    env->SetShortArrayRegion(g_audio_jarray, 0, count, g_audio_accum.data());
    env->CallVoidMethod(g_callback_obj, g_on_audio_mid, g_audio_jarray, count);
    g_audio_accum.clear();
    if (attached) g_jvm->DetachCurrentThread();
}

static void input_poll_cb(void) {}

static int16_t input_state_cb(unsigned port, unsigned device, unsigned index, unsigned id) {
    if (port != 0) return 0;
    if (device == RETRO_DEVICE_JOYPAD) {
        if (id >= 16) return 0;
        return (g_joypad_mask.load(std::memory_order_relaxed) & (1u << id)) ? 1 : 0;
    }
    if (device == RETRO_DEVICE_ANALOG && index == RETRO_DEVICE_INDEX_ANALOG_LEFT) {
        return (id == RETRO_DEVICE_ID_ANALOG_X)
            ? g_analog_lx.load(std::memory_order_relaxed)
            : g_analog_ly.load(std::memory_order_relaxed);
    }
    return 0;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_cod_psp_MainActivity_nativeInit(
    JNIEnv *env, jobject thiz,
    jstring corePath, jstring systemDir, jstring saveDir
) {
    const char *c_core = env->GetStringUTFChars(corePath, nullptr);
    const char *c_sys  = env->GetStringUTFChars(systemDir, nullptr);
    const char *c_save = env->GetStringUTFChars(saveDir, nullptr);

    g_system_dir = c_sys;
    g_save_dir   = c_save;

    g_core_handle = dlopen(c_core, RTLD_LAZY);
    env->ReleaseStringUTFChars(corePath, c_core);
    env->ReleaseStringUTFChars(systemDir, c_sys);
    env->ReleaseStringUTFChars(saveDir, c_save);

    if (!g_core_handle) {
        LOGE("dlopen failed: %s", dlerror());
        return JNI_FALSE;
    }

    p_retro_init              = (void(*)(void))dlsym(g_core_handle, "retro_init");
    p_retro_deinit            = (void(*)(void))dlsym(g_core_handle, "retro_deinit");
    p_retro_set_environment   = (void(*)(retro_environment_t))dlsym(g_core_handle, "retro_set_environment");
    p_retro_set_video_refresh = (void(*)(retro_video_refresh_t))dlsym(g_core_handle, "retro_set_video_refresh");
    p_retro_set_audio_sample  = (void(*)(retro_audio_sample_t))dlsym(g_core_handle, "retro_set_audio_sample");
    p_retro_set_audio_sample_batch = (void(*)(retro_audio_sample_batch_t))dlsym(g_core_handle, "retro_set_audio_sample_batch");
    p_retro_set_input_poll    = (void(*)(retro_input_poll_t))dlsym(g_core_handle, "retro_set_input_poll");
    p_retro_set_input_state   = (void(*)(retro_input_state_t))dlsym(g_core_handle, "retro_set_input_state");
    p_retro_set_controller_port_device = (void(*)(unsigned, unsigned))dlsym(g_core_handle, "retro_set_controller_port_device");
    p_retro_run               = (void(*)(void))dlsym(g_core_handle, "retro_run");
    p_retro_load_game         = (bool(*)(const struct retro_game_info*))dlsym(g_core_handle, "retro_load_game");
    p_retro_unload_game       = (void(*)(void))dlsym(g_core_handle, "retro_unload_game");

    if (!p_retro_init || !p_retro_run || !p_retro_load_game) return JNI_FALSE;

    if (g_callback_obj) env->DeleteGlobalRef(g_callback_obj);
    g_callback_obj = env->NewGlobalRef(thiz);
    jclass cls = env->GetObjectClass(thiz);
    g_on_audio_mid = env->GetMethodID(cls, "onAudioSamples", "([SI)V");
    if (!g_audio_jarray) {
        jshortArray arr = env->NewShortArray((jsize)AUDIO_BUF_SHORTS);
        g_audio_jarray = (jshortArray)env->NewGlobalRef(arr);
        env->DeleteLocalRef(arr);
    }
    g_audio_accum.reserve(AUDIO_BUF_SHORTS);

    p_retro_set_environment(env_cb);
    p_retro_set_video_refresh(video_refresh_cb);
    p_retro_set_audio_sample(audio_sample_cb);
    p_retro_set_audio_sample_batch(audio_batch_cb);
    p_retro_set_input_poll(input_poll_cb);
    p_retro_set_input_state(input_state_cb);

    p_retro_init();
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_cod_psp_MainActivity_nativeLoadGame(JNIEnv *env, jobject, jstring isoPath) {
    if (!p_retro_load_game) return JNI_FALSE;
    const char *c_iso = env->GetStringUTFChars(isoPath, nullptr);
    struct retro_game_info info = {};
    info.path = c_iso;
    bool ok = p_retro_load_game(&info);
    env->ReleaseStringUTFChars(isoPath, c_iso);
    if (ok && p_retro_set_controller_port_device) {
        p_retro_set_controller_port_device(0, RETRO_DEVICE_JOYPAD);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_cod_psp_MainActivity_nativeOnSurfaceCreated(JNIEnv *, jobject) {
    init_quad_renderer();
    ensure_fbo(960, 544);
    if (g_hw_render_set && g_hw_render.context_reset) {
        g_hw_render.context_reset();
        g_hw_context_ready = true;
    }
}

JNIEXPORT void JNICALL
Java_com_cod_psp_MainActivity_nativeOnSurfaceChanged(JNIEnv *, jobject, jint w, jint h) {
    g_view_w = (unsigned)w;
    g_view_h = (unsigned)h;
}

static int64_t now_ns() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static int64_t g_next_frame_ns = 0;

JNIEXPORT void JNICALL
Java_com_cod_psp_MainActivity_nativeStepFrame(JNIEnv *, jobject) {
    if (p_retro_run && g_hw_context_ready) {
        constexpr int64_t FRAME_NS = 16666667LL; // 60 FPS
        int64_t t = now_ns();
        if (g_next_frame_ns == 0 || (t - g_next_frame_ns) > 50000000LL) {
            g_next_frame_ns = t;
        } else if (t < g_next_frame_ns) {
            int64_t diff = g_next_frame_ns - t;
            struct timespec req = { diff / 1000000000LL, diff % 1000000000LL };
            nanosleep(&req, nullptr);
        }
        p_retro_run();
        flush_audio();
        g_next_frame_ns += FRAME_NS;
    }
}

JNIEXPORT void JNICALL
Java_com_cod_psp_MainActivity_nativeSetInput(
    JNIEnv *, jobject,
    jint mask, jint lx, jint ly, jint rx, jint ry
) {
    g_joypad_mask.store((uint32_t)mask, std::memory_order_relaxed);
    g_analog_lx.store((int16_t)lx, std::memory_order_relaxed);
    g_analog_ly.store((int16_t)ly, std::memory_order_relaxed);
    g_analog_rx.store((int16_t)rx, std::memory_order_relaxed);
    g_analog_ry.store((int16_t)ry, std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_com_cod_psp_MainActivity_nativeDestroy(JNIEnv *env, jobject) {
    g_hw_context_ready = false;
    if (g_hw_render_set && g_hw_render.context_destroy) {
        g_hw_render.context_destroy();
    }
    if (p_retro_unload_game) p_retro_unload_game();
    if (p_retro_deinit) p_retro_deinit();
    if (g_core_handle) {
        dlclose(g_core_handle);
        g_core_handle = nullptr;
    }
    if (g_callback_obj) {
        env->DeleteGlobalRef(g_callback_obj);
        g_callback_obj = nullptr;
    }
    if (g_audio_jarray) {
        env->DeleteGlobalRef(g_audio_jarray);
        g_audio_jarray = nullptr;
    }
}

}
