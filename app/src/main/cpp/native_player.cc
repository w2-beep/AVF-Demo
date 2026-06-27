// JNI bridge between Kotlin NativePlayer and avf::Player.
//
// Lifetime model:
//   nativeCreate()        -> jlong (raw pointer wrapped in Holder)
//   nativeDestroy(handle) -> deletes Holder
//
// All native methods take a jlong handle and reinterpret it as Holder*.
// A Holder owns one avf::Player + a JNI global ref to the Java listener
// object; callbacks attach to the JVM (avf runs callbacks on its own
// notify thread) and dispatch to Java methods cached at listener-set time.

#include <jni.h>

#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>

#include <atomic>
#include <cerrno>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>

#include "avf/api/player.h"
#include "avf/core/clock_time.h"
#include "avf/core/error.h"
#include "avf/core/file_sink.h"
#include "avf/core/logger.h"
#include "avf/core/result.h"
#include "avf/platforms/android/android_jvm.h"

namespace {

constexpr const char* TAG = "AVFDemo/JNI";

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

JavaVM* g_jvm = nullptr;

// Logger ownership is process-global, not per-Player. We install the logcat
// sink unconditionally on JNI_OnLoad; the FileSink is opt-in via
// nativeInstallLogSink(path) so Java decides where the file lives (which
// depends on runtime permission state — /sdcard/AVF/ needs
// MANAGE_EXTERNAL_STORAGE, app-private external dir does not).
std::once_flag g_logcat_sink_flag;
std::mutex g_file_sink_mu;
std::shared_ptr<avf::FileSink> g_file_sink;  // active sink, may be swapped
std::string g_file_sink_path;

class JniEnvAttacher {
 public:
    JniEnvAttacher() {
        if (!g_jvm) return;
        if (g_jvm->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6)
            == JNI_OK) {
            return;
        }
        if (g_jvm->AttachCurrentThread(&env_, nullptr) == JNI_OK) {
            attached_ = true;
        }
    }
    ~JniEnvAttacher() {
        if (attached_ && g_jvm) g_jvm->DetachCurrentThread();
    }
    JNIEnv* env() const { return env_; }

 private:
    JNIEnv* env_      = nullptr;
    bool    attached_ = false;
};

struct Holder {
    std::unique_ptr<avf::Player> player;

    // The Java listener — set via nativeSetListener. Accessed from the avf
    // notify-thread, so we guard updates with cb_mu_.
    std::mutex cb_mu;
    jobject    listener            = nullptr;  // global ref
    jmethodID  on_prepared         = nullptr;
    jmethodID  on_error            = nullptr;
    jmethodID  on_state            = nullptr;
    jmethodID  on_eos              = nullptr;
    jmethodID  on_seek_done        = nullptr;
    jmethodID  on_seek_complete    = nullptr;
    jmethodID  on_first_frame      = nullptr;

    Holder() : player(std::make_unique<avf::Player>()) {}
};

Holder* holder_of(jlong h) { return reinterpret_cast<Holder*>(h); }

jstring make_jstring(JNIEnv* env, const std::string& s) {
    return env->NewStringUTF(s.c_str());
}

// Strip the directory part of a __FILE__ path so logcat only shows the
// basename (e.g. "player.cc"). The compiler-supplied __FILE__ tends to be
// an absolute path on Android NDK builds, which is too noisy in logcat.
const char* short_file(const char* path) {
    if (!path) return "?";
    const char* slash = std::strrchr(path, '/');
    return slash ? slash + 1 : path;
}

// Bridge avf's Logger to Android logcat. AVF_INFO / AVF_ERROR otherwise go
// to stderr, which the Android system silently drops, so we'd never see the
// actual errbuf coming back from FFmpeg.
void logcat_sink(const avf::LogRecord& rec) {
    int prio = ANDROID_LOG_DEBUG;
    switch (rec.level) {
        case avf::LogLevel::Trace: prio = ANDROID_LOG_VERBOSE; break;
        case avf::LogLevel::Debug: prio = ANDROID_LOG_DEBUG;   break;
        case avf::LogLevel::Info:  prio = ANDROID_LOG_INFO;    break;
        case avf::LogLevel::Warn:  prio = ANDROID_LOG_WARN;    break;
        case avf::LogLevel::Error: prio = ANDROID_LOG_ERROR;   break;
        case avf::LogLevel::Off:   return;
    }
    __android_log_print(prio, rec.category ? rec.category : "avf",
                        "[%s:%d] %s",
                        short_file(rec.file), rec.line, rec.message.c_str());
}

// Logcat-only sink. Always installed, no path dependency.
void install_logcat_sink_once() {
    std::call_once(g_logcat_sink_flag, []() {
        avf::Logger::instance().set_sink(&logcat_sink);
        avf::Logger::instance().set_level(avf::LogLevel::Debug);
        LOGI("logcat sink installed");
    });
}

// Install (or replace) the rotating FileSink. Calls with the same path as
// the active sink are no-ops. Returns true if the sink ended up pointing at
// `path` after the call.
bool install_file_sink(const std::string& path) {
    if (path.empty()) {
        LOGW("install_file_sink: empty path, skipping");
        return false;
    }
    std::lock_guard<std::mutex> lk(g_file_sink_mu);
    if (g_file_sink && g_file_sink_path == path) return true;

    avf::FileSinkOptions opts;
    opts.path           = path;
    opts.max_size_bytes = 500u * 1024u * 1024u;
    opts.max_files      = 2;
    opts.async          = true;
    opts.flush_each     = false;

    auto fs = std::make_shared<avf::FileSink>(opts);
    avf::Logger::instance().set_sink(avf::make_multi_sink({
        avf::FileSink::as_sink(fs),
        &logcat_sink,
    }));
    g_file_sink      = std::move(fs);
    g_file_sink_path = path;
    LOGI("file sink installed: %s", path.c_str());
    return true;
}

// -------------------------------------------------------------------------
// Callback wiring. All wiring stays in C++; callbacks marshal arguments to
// the cached Java methods on the listener object.
// -------------------------------------------------------------------------
void wire_callbacks(Holder* h) {
    avf::Player* p = h->player.get();

    p->on_prepared([h](int code, const std::string& msg) {
        JniEnvAttacher att;
        if (!att.env()) return;
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (!h->listener || !h->on_prepared) return;
        jstring jmsg = make_jstring(att.env(), msg);
        const jboolean ok = (code == 0) ? JNI_TRUE : JNI_FALSE;
        att.env()->CallVoidMethod(h->listener, h->on_prepared, ok, jmsg);
        att.env()->DeleteLocalRef(jmsg);
    });

    p->on_error([h](int code, const std::string& msg) {
        JniEnvAttacher att;
        if (!att.env()) return;
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (!h->listener || !h->on_error) return;
        jstring jmsg = make_jstring(att.env(), msg);
        att.env()->CallVoidMethod(h->listener, h->on_error,
                                  static_cast<jint>(code), jmsg);
        att.env()->DeleteLocalRef(jmsg);
    });

    p->on_state_changed([h](int from, int to) {
        JniEnvAttacher att;
        if (!att.env()) return;
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (!h->listener || !h->on_state) return;
        att.env()->CallVoidMethod(h->listener, h->on_state,
                                  static_cast<jint>(from),
                                  static_cast<jint>(to));
    });

    p->on_eos([h]() {
        JniEnvAttacher att;
        if (!att.env()) return;
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (!h->listener || !h->on_eos) return;
        att.env()->CallVoidMethod(h->listener, h->on_eos);
    });

    p->on_seek_done([h](bool success, avf::ClockTime pos) {
        JniEnvAttacher att;
        if (!att.env()) return;
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (!h->listener || !h->on_seek_done) return;
        att.env()->CallVoidMethod(h->listener, h->on_seek_done,
                                  static_cast<jboolean>(success),
                                  static_cast<jlong>(pos.milliseconds()));
    });

    p->on_seek_complete([h]() {
        JniEnvAttacher att;
        if (!att.env()) return;
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (!h->listener || !h->on_seek_complete) return;
        att.env()->CallVoidMethod(h->listener, h->on_seek_complete);
    });

    p->on_first_frame_rendered([h]() {
        JniEnvAttacher att;
        if (!att.env()) return;
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (!h->listener || !h->on_first_frame) return;
        att.env()->CallVoidMethod(h->listener, h->on_first_frame);
    });
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    g_jvm = vm;
    // Share the JVM with avf-core. AndroidGLVideoSink needs it to
    // construct SurfaceTexture/Surface via JNI on its render thread.
    avf::android::set_jvm(vm);
    LOGI("JNI_OnLoad");
    install_logcat_sink_once();
    return JNI_VERSION_1_6;
}

#define JNI_FN(ret, name) \
    JNIEXPORT ret JNICALL \
    Java_com_example_audio_1video_1framework_1demo_NativePlayer_##name

// --- lifetime -----------------------------------------------------------------

JNI_FN(jlong, nativeCreate)(JNIEnv* /*env*/, jobject /*self*/, jobject /*app_ctx*/) {
    auto* h = new Holder();
    wire_callbacks(h);
    LOGI("nativeCreate -> %p", h);
    return reinterpret_cast<jlong>(h);
}

JNIEXPORT jboolean JNICALL
Java_com_example_audio_1video_1framework_1demo_NativePlayer_nativeInstallLogSink(
        JNIEnv* env, jclass /*clazz*/, jstring jpath) {
    if (!jpath) return JNI_FALSE;
    const char* c = env->GetStringUTFChars(jpath, nullptr);
    std::string path = c ? c : "";
    env->ReleaseStringUTFChars(jpath, c);
    return install_file_sink(path) ? JNI_TRUE : JNI_FALSE;
}

// Bridge a host (Kotlin) log line into avf's Logger so UI logs land in the
// SAME file/logcat sink as native logs (unified "看日志"). [level] is the
// avf::LogLevel ordinal (0=Trace..4=Error). category is the caller's tag.
JNIEXPORT void JNICALL
Java_com_example_audio_1video_1framework_1demo_NativePlayer_nativeLog(
        JNIEnv* env, jclass /*clazz*/, jint level, jstring jtag, jstring jmsg) {
    avf::LogLevel lvl = avf::LogLevel::Info;
    if (level >= static_cast<int>(avf::LogLevel::Trace) &&
        level <= static_cast<int>(avf::LogLevel::Error)) {
        lvl = static_cast<avf::LogLevel>(level);
    }
    const char* tagc = jtag ? env->GetStringUTFChars(jtag, nullptr) : nullptr;
    const char* msgc = jmsg ? env->GetStringUTFChars(jmsg, nullptr) : nullptr;
    // FileSink is async and LogRecord.category is a borrowed const char*. Bake
    // the host tag INTO the (copied) message and use a string-literal category
    // so nothing dangles after we release the JNI strings.
    std::string msg = std::string("[") + (tagc ? tagc : "") + "] " +
                      (msgc ? msgc : "");
    avf::Logger::instance().log(lvl, "host", "ui", 0, "host", std::move(msg));
    if (tagc) env->ReleaseStringUTFChars(jtag, tagc);
    if (msgc) env->ReleaseStringUTFChars(jmsg, msgc);
}

JNI_FN(void, nativeDestroy)(JNIEnv* env, jobject, jlong handle) {
    auto* h = holder_of(handle);
    if (!h) return;
    {
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (h->listener) {
            env->DeleteGlobalRef(h->listener);
            h->listener = nullptr;
        }
    }
    delete h;
    LOGI("nativeDestroy %p", h);
}

JNI_FN(void, nativeSetListener)(JNIEnv* env, jobject, jlong handle, jobject listener) {
    auto* h = holder_of(handle);
    if (!h) return;
    std::lock_guard<std::mutex> lk(h->cb_mu);

    if (h->listener) {
        env->DeleteGlobalRef(h->listener);
        h->listener = nullptr;
    }
    if (!listener) {
        h->on_prepared = h->on_error = h->on_state = h->on_eos =
            h->on_seek_done = h->on_seek_complete = h->on_first_frame = nullptr;
        return;
    }

    h->listener = env->NewGlobalRef(listener);
    jclass cls  = env->GetObjectClass(h->listener);
    h->on_prepared      = env->GetMethodID(cls, "onPrepared",          "(ZLjava/lang/String;)V");
    h->on_error         = env->GetMethodID(cls, "onError",             "(ILjava/lang/String;)V");
    h->on_state         = env->GetMethodID(cls, "onStateChanged",      "(II)V");
    h->on_eos           = env->GetMethodID(cls, "onEos",               "()V");
    h->on_seek_done     = env->GetMethodID(cls, "onSeekDone",          "(ZJ)V");
    h->on_seek_complete = env->GetMethodID(cls, "onSeekComplete",      "()V");
    h->on_first_frame   = env->GetMethodID(cls, "onFirstFrameRendered", "()V");

    if (!h->on_prepared || !h->on_error || !h->on_state || !h->on_eos
        || !h->on_seek_done || !h->on_seek_complete || !h->on_first_frame) {
        LOGE("listener interface mismatch — some method IDs are null");
    }
}

// --- configuration -----------------------------------------------------------

JNI_FN(jboolean, nativeSetSurface)(JNIEnv* env, jobject, jlong handle, jobject surface) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    ANativeWindow* win = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    auto r = h->player->set_video_surface(win);
    if (!r) {
        LOGE("set_video_surface failed: %s", r.error().message().c_str());
        if (win) ANativeWindow_release(win);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNI_FN(jboolean, nativeSetUri)(JNIEnv* env, jobject, jlong handle, jstring juri) {
    auto* h = holder_of(handle);
    if (!h || !juri) return JNI_FALSE;
    const char* c = env->GetStringUTFChars(juri, nullptr);
    std::string uri = c ? c : "";
    env->ReleaseStringUTFChars(juri, c);
    auto r = h->player->set_uri(uri);
    if (!r) {
        LOGE("set_uri(%s) failed: %s", uri.c_str(), r.error().message().c_str());
        return JNI_FALSE;
    }
    LOGI("set_uri ok: %s", uri.c_str());
    return JNI_TRUE;
}

JNI_FN(jboolean, nativeSetFd)(JNIEnv*, jobject, jlong handle, jint fd) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    auto r = h->player->set_source_fd(static_cast<int>(fd));
    if (!r) {
        LOGE("set_source_fd(%d) failed: %s",
             static_cast<int>(fd), r.error().message().c_str());
        return JNI_FALSE;
    }
    LOGI("set_source_fd ok: %d", static_cast<int>(fd));
    return JNI_TRUE;
}

JNI_FN(jboolean, nativeSetLoop)(JNIEnv*, jobject, jlong handle, jboolean loop) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    auto r = h->player->set_loop(loop == JNI_TRUE);
    if (!r) {
        LOGE("set_loop failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// --- control -----------------------------------------------------------------

#define SIMPLE_CTRL(name, method)                                              \
JNI_FN(jboolean, name)(JNIEnv*, jobject, jlong handle) {                       \
    auto* h = holder_of(handle);                                               \
    if (!h) return JNI_FALSE;                                                  \
    auto r = h->player->method();                                              \
    if (!r) {                                                                  \
        LOGE(#method " failed: %s", r.error().message().c_str());              \
        return JNI_FALSE;                                                      \
    }                                                                          \
    return JNI_TRUE;                                                           \
}

SIMPLE_CTRL(nativePrepareAsync, prepare_async)
SIMPLE_CTRL(nativePlay,         play)
SIMPLE_CTRL(nativePause,        pause)
SIMPLE_CTRL(nativeStop,         stop)
#undef SIMPLE_CTRL

JNI_FN(jboolean, nativeSeek)(JNIEnv*, jobject, jlong handle, jlong position_ms) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    auto r = h->player->seek(avf::ClockTime::from_milliseconds(position_ms));
    if (!r) {
        LOGW("seek(%lld ms) failed: %s",
             static_cast<long long>(position_ms), r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// --- queries -----------------------------------------------------------------

JNI_FN(jlong, nativePosition)(JNIEnv*, jobject, jlong handle) {
    auto* h = holder_of(handle);
    if (!h) return -1;
    auto r = h->player->position();
    if (!r) return -1;
    return static_cast<jlong>(r.value().milliseconds());
}

JNI_FN(jlong, nativeDuration)(JNIEnv*, jobject, jlong handle) {
    auto* h = holder_of(handle);
    if (!h) return -1;
    auto r = h->player->duration();
    if (!r) return -1;
    return static_cast<jlong>(r.value().milliseconds());
}

JNI_FN(jint, nativePrepareState)(JNIEnv*, jobject, jlong handle) {
    auto* h = holder_of(handle);
    if (!h) return -1;
    return static_cast<jint>(h->player->prepare_state());
}

}  // extern "C"
