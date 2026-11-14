// JNI bridge between Kotlin NativeEditor and avf::Editor.
//
// Mirrors native_player.cc's Holder model: nativeCreate() allocates an
// Editor + a global ref to the Java listener; nativeDestroy() frees both.
// All callbacks (on_eos / on_error / on_first_frame_rendered) fire on
// avf's internal notify thread; the Java side is expected to marshal
// onto the UI thread.

#include <jni.h>

#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>

#include <GLES3/gl3.h>
#include <algorithm>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>
#include <chrono>
#include <cstdio>
#include <optional>

#include "avf/api/editor.h"
#include "avf/core/clock_time.h"
#include "avf/core/error.h"
#include "avf/core/logger.h"
#include "avf/core/result.h"
#include "avf/platforms/android/android_jvm.h"
#include "avf/platforms/android/face_landmark_detector.h"

namespace {

constexpr const char* TAG = "AVFDemo/JNI/Editor";

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// Editor needs to outlive callback dispatches, so we keep both the Editor
// and the Java listener under one Holder. ANativeWindow is also stashed
// here: avf doesn't take ownership of the window, so we release it on
// destroy / setPreviewSurface(null).
struct Holder {
    std::unique_ptr<avf::Editor> editor;

    std::mutex      cb_mu;
    jobject         listener           = nullptr;  // global ref
    jmethodID       on_error           = nullptr;
    jmethodID       on_eos             = nullptr;
    jmethodID       on_first_frame     = nullptr;
    jmethodID       on_export_progress = nullptr;
    jmethodID       on_export_done     = nullptr;
    jmethodID       on_reverse_progress = nullptr;  // 倒放物化 (ADR-0031)
    jmethodID       on_reverse_done     = nullptr;
    jmethodID       on_film_anchor      = nullptr;  // ADR-0044 double-buffer anchor

    std::mutex      win_mu;
    ANativeWindow*  preview_window   = nullptr;
    // ADR-0044 double-buffer: {0,1} Main band A/B, {2,3} Overlay band A/B (addendum).
    ANativeWindow*  filmstrip_window[4] = {nullptr, nullptr, nullptr, nullptr};

    // Keyframes staged for the NEXT addClip*, by channel (ADR-0033). The Kotlin
    // side calls stageKeyframe() zero or more times, then addClip consumes and
    // clears these into the clip's animated_properties.
    struct StagedKey { int channel; int64_t source_time_us; float value; };
    std::vector<StagedKey> staged_keys;

    // Per-glyph TextAnim curves staged for the NEXT addTextClip (issue 0038).
    // Disjoint from `staged_keys` so the whole-block animated_properties stay
    // unchanged: TextAnim has its own 5 channels (opacity/scale/tx/ty/rotation)
    // plus a single stagger_step phase-shift between glyphs.
    struct StagedTextAnimKey { int channel; int64_t source_time_us; float value; };
    std::vector<StagedTextAnimKey> staged_text_anim_keys;
    int64_t                        staged_text_anim_stagger_us = 0;

    Holder() : editor(std::make_unique<avf::Editor>()) {}

    Holder(const Holder&)            = delete;
    Holder& operator=(const Holder&) = delete;
    ~Holder() {
        // Drop the editor first so its pipeline walks to NULL and releases
        // the borrowed ANativeWindow before we drop our reference.
        editor.reset();
        if (preview_window) ANativeWindow_release(preview_window);
        for (auto* w : filmstrip_window) if (w) ANativeWindow_release(w);
    }
};

Holder* holder_of(jlong h) { return reinterpret_cast<Holder*>(h); }

// Drain the Holder's staged Keyframes into a clip's animated_properties,
// grouping by channel into one Property Curve each (ADR-0033/0034). Channel
// ordinals match avf::AnimChannel (0 = Opacity, 1 = Gain, 2 = Scale,
// 3 = TranslateX, 4 = TranslateY, 5 = Rotation). Cleared after consumption so
// the next clip starts fresh.
void consume_staged_keyframes(Holder* h, avf::ClipDescriptor& clip) {
    if (h->staged_keys.empty()) return;
    constexpr int kChannels = 6;
    std::vector<avf::Keyframe> by_channel[kChannels];
    for (const auto& k : h->staged_keys) {
        if (k.channel < 0 || k.channel >= kChannels) continue;
        by_channel[k.channel].push_back(
            avf::Keyframe{avf::ClockTime::from_microseconds(k.source_time_us),
                          k.value, avf::Interp::Linear});
    }
    // Per-channel counts BEFORE moving the vectors, for the diagnostic below
    // (demo ADR-0004): lets /sdcard/AVF/avf-demo.log confirm Keyframes actually
    // reached the core for this clip, and on which channels.
    const std::size_t total = h->staged_keys.size();
    const std::size_t n_op = by_channel[0].size(), n_gain = by_channel[1].size(),
                      n_sc = by_channel[2].size(), n_tx = by_channel[3].size(),
                      n_ty = by_channel[4].size(), n_rot = by_channel[5].size();
    int curves = 0;
    for (int ch = 0; ch < kChannels; ++ch) {
        if (by_channel[ch].empty()) continue;
        avf::AnimatedProperty ap;
        ap.channel = static_cast<avf::AnimChannel>(ch);
        ap.curve   = avf::PropertyCurve(std::move(by_channel[ch]));
        clip.animated_properties.push_back(std::move(ap));
        ++curves;
    }
    AVF_INFO("KeyframeAuthoring",
             "clip '%s': drained %zu keyframe(s) -> %d curve(s) "
             "[Opacity=%zu Scale=%zu TranslateX=%zu TranslateY=%zu Rotation=%zu Gain=%zu]",
             clip.id.c_str(), total, curves, n_op, n_sc, n_tx, n_ty, n_rot, n_gain);
    h->staged_keys.clear();
}

// Drain the Holder's per-glyph TextAnim staging into `clip.text_anim` (issue
// 0038). Channels are 0..4 ⇒ {opacity, scale, translate_x, translate_y,
// rotation}; out-of-range channels are ignored. The stagger_step crosses JNI
// as microseconds (default 0 = lockstep). Cleared after consumption so the
// next Text Clip starts fresh.
void consume_staged_text_anim(Holder* h, avf::ClipDescriptor& clip) {
    if (h->staged_text_anim_keys.empty() &&
        h->staged_text_anim_stagger_us == 0) {
        return;
    }
    constexpr int kTextAnimChannels = 5;
    std::vector<avf::Keyframe> by_channel[kTextAnimChannels];
    for (const auto& k : h->staged_text_anim_keys) {
        if (k.channel < 0 || k.channel >= kTextAnimChannels) continue;
        by_channel[k.channel].push_back(
            avf::Keyframe{avf::ClockTime::from_microseconds(k.source_time_us),
                          k.value, avf::Interp::Linear});
    }
    auto take = [&](int ch) {
        return by_channel[ch].empty()
                   ? avf::PropertyCurve{}
                   : avf::PropertyCurve(std::move(by_channel[ch]));
    };
    clip.text_anim.opacity      = take(0);
    clip.text_anim.scale        = take(1);
    clip.text_anim.translate_x  = take(2);
    clip.text_anim.translate_y  = take(3);
    clip.text_anim.rotation     = take(4);
    clip.text_anim.stagger_step =
        avf::ClockTime::from_microseconds(h->staged_text_anim_stagger_us);
    h->staged_text_anim_keys.clear();
    h->staged_text_anim_stagger_us = 0;
}

// Cached jclass + FieldIDs for com/example/audio_video_framework_demo/EffectInstance.
// Populated lazily on first use (no JNI_OnLoad to keep this translation unit
// self-contained alongside native_player.cc's own JNI_OnLoad). ADR-0012
// records the deliberate deviation from AVF's "primitives only over JNI"
// precedent — the dataclass keeps Effect Instance from drowning in nested
// arrays as 0020 keyframes / 0022 generative effects extend the shape.
struct EffectInstanceJni {
    jclass    cls         = nullptr;  // global ref
    jfieldID  fid_name    = nullptr;
    jfieldID  fid_keys    = nullptr;
    jfieldID  fid_values  = nullptr;
    bool      initialised = false;

    bool ensure(JNIEnv* env) {
        if (initialised) return true;
        jclass local = env->FindClass(
            "com/example/audio_video_framework_demo/EffectInstance");
        if (!local) {
            LOGE("FindClass(EffectInstance) failed");
            if (env->ExceptionCheck()) env->ExceptionClear();
            return false;
        }
        cls = static_cast<jclass>(env->NewGlobalRef(local));
        env->DeleteLocalRef(local);
        if (!cls) return false;
        fid_name   = env->GetFieldID(cls, "name",        "Ljava/lang/String;");
        fid_keys   = env->GetFieldID(cls, "paramKeys",   "[Ljava/lang/String;");
        fid_values = env->GetFieldID(cls, "paramValues", "[[F");
        if (!fid_name || !fid_keys || !fid_values) {
            LOGE("EffectInstance fields not found (name=%p keys=%p vals=%p)",
                 fid_name, fid_keys, fid_values);
            if (env->ExceptionCheck()) env->ExceptionClear();
            return false;
        }
        initialised = true;
        return true;
    }
};

EffectInstanceJni& effect_jni() {
    static EffectInstanceJni j;
    return j;
}

// Read one EffectInstance jobject into avf::EffectInstance. Tolerates a null
// or shape-broken instance by leaving `out` partially filled; the C++ side
// validates effect names later.
bool effect_instance_from_jobject(JNIEnv* env, jobject jinst,
                                   avf::EffectInstance& out) {
    if (!jinst) return false;
    auto& j = effect_jni();
    if (!j.ensure(env)) return false;

    auto jname = static_cast<jstring>(env->GetObjectField(jinst, j.fid_name));
    if (jname) {
        const char* cname = env->GetStringUTFChars(jname, nullptr);
        if (cname) {
            out.name = cname;
            env->ReleaseStringUTFChars(jname, cname);
        }
        env->DeleteLocalRef(jname);
    }

    auto jkeys = static_cast<jobjectArray>(env->GetObjectField(jinst, j.fid_keys));
    auto jvals = static_cast<jobjectArray>(env->GetObjectField(jinst, j.fid_values));
    if (!jkeys || !jvals) {
        if (jkeys) env->DeleteLocalRef(jkeys);
        if (jvals) env->DeleteLocalRef(jvals);
        return true;  // empty params is fine — definition defaults apply
    }
    const jsize n = env->GetArrayLength(jkeys);
    if (n != env->GetArrayLength(jvals)) {
        LOGE("EffectInstance: paramKeys/Values length mismatch");
        env->DeleteLocalRef(jkeys);
        env->DeleteLocalRef(jvals);
        return false;
    }
    for (jsize i = 0; i < n; ++i) {
        auto jkey = static_cast<jstring>(env->GetObjectArrayElement(jkeys, i));
        auto jval = static_cast<jfloatArray>(env->GetObjectArrayElement(jvals, i));
        if (!jkey || !jval) {
            if (jkey) env->DeleteLocalRef(jkey);
            if (jval) env->DeleteLocalRef(jval);
            continue;
        }
        std::string key;
        if (const char* ck = env->GetStringUTFChars(jkey, nullptr)) {
            key = ck;
            env->ReleaseStringUTFChars(jkey, ck);
        }
        env->DeleteLocalRef(jkey);

        const jsize fn = env->GetArrayLength(jval);
        if (fn < 1 || fn > 4) {
            LOGW("EffectInstance param '%s' has %d floats; skipping",
                 key.c_str(), static_cast<int>(fn));
            env->DeleteLocalRef(jval);
            continue;
        }
        float buf[4] = {0.0f, 0.0f, 0.0f, 0.0f};
        env->GetFloatArrayRegion(jval, 0, fn, buf);
        env->DeleteLocalRef(jval);

        avf::ParamValue pv;
        pv.kind = static_cast<avf::ParamValue::Kind>(fn);
        for (jsize k = 0; k < fn; ++k) pv.v[k] = buf[k];
        out.params[std::move(key)] = pv;
    }
    env->DeleteLocalRef(jkeys);
    env->DeleteLocalRef(jvals);
    return true;
}

// Walk Object[] of EffectInstance, append each successfully decoded one to out.
void effects_from_jarray(JNIEnv* env, jobjectArray jeffects,
                         std::vector<avf::EffectInstance>& out) {
    if (!jeffects) return;
    const jsize n = env->GetArrayLength(jeffects);
    out.reserve(out.size() + static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        jobject jinst = env->GetObjectArrayElement(jeffects, i);
        if (!jinst) continue;
        avf::EffectInstance inst;
        if (effect_instance_from_jobject(env, jinst, inst)) {
            out.push_back(std::move(inst));
        }
        env->DeleteLocalRef(jinst);
    }
}

// Cached jclass + FieldIDs for com/example/audio_video_framework_demo/TextStyle.
// Same lazy-FieldID pattern as EffectInstanceJni (ADR-0012); keeps the styled
// TextSpec from exploding nativeAddTextClip into a dozen extra primitive params
// (ADR-0036 — TextSpec crosses JNI as a data class).
struct TextStyleJni {
    jclass   cls = nullptr;  // global ref
    jfieldID f_outline_w = nullptr, f_outline_rgba = nullptr;
    jfieldID f_sh_on = nullptr, f_sh_dx = nullptr, f_sh_dy = nullptr,
             f_sh_soft = nullptr, f_sh_rgba = nullptr;
    jfieldID f_bg_on = nullptr, f_bg_rgba = nullptr, f_bg_radius = nullptr,
             f_bg_pad = nullptr;
    jfieldID f_align = nullptr, f_letter = nullptr, f_line = nullptr,
             f_wrap = nullptr;
    jfieldID f_grad_angle = nullptr, f_grad_pos = nullptr, f_grad_col = nullptr;
    jfieldID f_glow_on = nullptr, f_glow_rgba = nullptr, f_glow_radius = nullptr,
             f_glow_int = nullptr;
    bool initialised = false;

    bool ensure(JNIEnv* env) {
        if (initialised) return true;
        jclass local = env->FindClass(
            "com/example/audio_video_framework_demo/TextStyle");
        if (!local) {
            LOGE("FindClass(TextStyle) failed");
            if (env->ExceptionCheck()) env->ExceptionClear();
            return false;
        }
        cls = static_cast<jclass>(env->NewGlobalRef(local));
        env->DeleteLocalRef(local);
        if (!cls) return false;
        f_outline_w    = env->GetFieldID(cls, "outlineWidth", "F");
        f_outline_rgba = env->GetFieldID(cls, "outlineRgba", "J");
        f_sh_on        = env->GetFieldID(cls, "shadowEnabled", "Z");
        f_sh_dx        = env->GetFieldID(cls, "shadowDx", "F");
        f_sh_dy        = env->GetFieldID(cls, "shadowDy", "F");
        f_sh_soft      = env->GetFieldID(cls, "shadowSoftness", "F");
        f_sh_rgba      = env->GetFieldID(cls, "shadowRgba", "J");
        f_bg_on        = env->GetFieldID(cls, "backgroundEnabled", "Z");
        f_bg_rgba      = env->GetFieldID(cls, "backgroundRgba", "J");
        f_bg_radius    = env->GetFieldID(cls, "backgroundRadius", "F");
        f_bg_pad       = env->GetFieldID(cls, "backgroundPadding", "F");
        f_align        = env->GetFieldID(cls, "align", "I");
        f_letter       = env->GetFieldID(cls, "letterSpacing", "F");
        f_line         = env->GetFieldID(cls, "lineSpacing", "F");
        f_wrap         = env->GetFieldID(cls, "wrapWidth", "F");
        f_grad_angle   = env->GetFieldID(cls, "gradientAngle", "F");
        f_grad_pos     = env->GetFieldID(cls, "gradientStopPositions", "[F");
        f_grad_col     = env->GetFieldID(cls, "gradientStopColors", "[J");
        f_glow_on      = env->GetFieldID(cls, "glowEnabled", "Z");
        f_glow_rgba    = env->GetFieldID(cls, "glowRgba", "J");
        f_glow_radius  = env->GetFieldID(cls, "glowRadius", "F");
        f_glow_int     = env->GetFieldID(cls, "glowIntensity", "F");
        if (!f_outline_w || !f_outline_rgba || !f_sh_on || !f_bg_on || !f_align ||
            !f_wrap || !f_grad_angle || !f_grad_pos || !f_grad_col ||
            !f_glow_on || !f_glow_radius) {
            LOGE("TextStyle fields not found");
            if (env->ExceptionCheck()) env->ExceptionClear();
            return false;
        }
        initialised = true;
        return true;
    }
};

TextStyleJni& text_style_jni() {
    static TextStyleJni j;
    return j;
}

// Apply a TextStyle jobject onto a TextSpec's style fields. A null style leaves
// the spec at plain-fill defaults.
void apply_text_style(JNIEnv* env, jobject jstyle, avf::TextSpec& spec) {
    if (!jstyle) return;
    auto& j = text_style_jni();
    if (!j.ensure(env)) return;

    spec.outline.width = env->GetFloatField(jstyle, j.f_outline_w);
    spec.outline.rgba =
        static_cast<std::uint32_t>(env->GetLongField(jstyle, j.f_outline_rgba));

    spec.shadow.enabled  = env->GetBooleanField(jstyle, j.f_sh_on) == JNI_TRUE;
    spec.shadow.dx       = env->GetFloatField(jstyle, j.f_sh_dx);
    spec.shadow.dy       = env->GetFloatField(jstyle, j.f_sh_dy);
    spec.shadow.softness = env->GetFloatField(jstyle, j.f_sh_soft);
    spec.shadow.rgba =
        static_cast<std::uint32_t>(env->GetLongField(jstyle, j.f_sh_rgba));

    spec.background.enabled = env->GetBooleanField(jstyle, j.f_bg_on) == JNI_TRUE;
    spec.background.rgba =
        static_cast<std::uint32_t>(env->GetLongField(jstyle, j.f_bg_rgba));
    spec.background.radius  = env->GetFloatField(jstyle, j.f_bg_radius);
    spec.background.padding = env->GetFloatField(jstyle, j.f_bg_pad);

    const jint a = env->GetIntField(jstyle, j.f_align);
    spec.align = a == 1   ? avf::TextSpec::Align::Center
                 : a == 2 ? avf::TextSpec::Align::Right
                          : avf::TextSpec::Align::Left;
    spec.letter_spacing = env->GetFloatField(jstyle, j.f_letter);
    spec.line_spacing   = env->GetFloatField(jstyle, j.f_line);
    spec.wrap_width     = env->GetFloatField(jstyle, j.f_wrap);

    // Gradient Fill (CONTEXT "Gradient Fill"): angle + two parallel arrays
    // (positions, colours). The engine treats < 2 stops as solid fill.
    spec.gradient.angle_deg = env->GetFloatField(jstyle, j.f_grad_angle);
    spec.gradient.stops.clear();
    {
        auto jpos = static_cast<jfloatArray>(
            env->GetObjectField(jstyle, j.f_grad_pos));
        auto jcol = static_cast<jlongArray>(
            env->GetObjectField(jstyle, j.f_grad_col));
        if (jpos && jcol) {
            const jsize n = std::min(env->GetArrayLength(jpos),
                                     env->GetArrayLength(jcol));
            jfloat* p = env->GetFloatArrayElements(jpos, nullptr);
            jlong*  c = env->GetLongArrayElements(jcol, nullptr);
            for (jsize i = 0; i < n; ++i) {
                avf::TextSpec::GradientStop s;
                s.position = static_cast<float>(p[i]);
                s.rgba     = static_cast<std::uint32_t>(c[i]);
                spec.gradient.stops.push_back(s);
            }
            env->ReleaseFloatArrayElements(jpos, p, JNI_ABORT);
            env->ReleaseLongArrayElements(jcol, c, JNI_ABORT);
        }
        if (jpos) env->DeleteLocalRef(jpos);
        if (jcol) env->DeleteLocalRef(jcol);
    }

    // 外发光 (CONTEXT "Glow").
    spec.glow.enabled   = env->GetBooleanField(jstyle, j.f_glow_on) == JNI_TRUE;
    spec.glow.rgba =
        static_cast<std::uint32_t>(env->GetLongField(jstyle, j.f_glow_rgba));
    spec.glow.radius    = env->GetFloatField(jstyle, j.f_glow_radius);
    spec.glow.intensity = env->GetFloatField(jstyle, j.f_glow_int);
}

void wire_callbacks(Holder* h) {
    avf::Editor* e = h->editor.get();

    e->on_error([h](int code, const std::string& msg) {
        avf::android::EnvAttacher att;
        if (!att.ok()) return;
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (!h->listener || !h->on_error) return;
        jstring jmsg = att.env()->NewStringUTF(msg.c_str());
        att.env()->CallVoidMethod(h->listener, h->on_error,
                                  static_cast<jint>(code), jmsg);
        att.env()->DeleteLocalRef(jmsg);
    });

    e->on_eos([h]() {
        avf::android::EnvAttacher att;
        if (!att.ok()) return;
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (!h->listener || !h->on_eos) return;
        att.env()->CallVoidMethod(h->listener, h->on_eos);
    });

    e->on_first_frame_rendered([h]() {
        avf::android::EnvAttacher att;
        if (!att.ok()) return;
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (!h->listener || !h->on_first_frame) return;
        att.env()->CallVoidMethod(h->listener, h->on_first_frame);
    });

    // ADR-0044 (double-buffer anchor): a Filmstrip Band for `anchor` is on-screen.
    // Fires on a FilmstripRenderer GL thread; EnvAttacher attaches it to the JVM.
    e->on_filmstrip_anchor_presented([h](avf::ClockTime anchor) {
        avf::android::EnvAttacher att;
        if (!att.ok()) return;
        std::lock_guard<std::mutex> lk(h->cb_mu);
        if (!h->listener || !h->on_film_anchor) return;
        att.env()->CallVoidMethod(
            h->listener, h->on_film_anchor,
            static_cast<jlong>(anchor.is_valid() ? anchor.microseconds() : 0));
    });
}

}  // namespace

extern "C" {

#define JNI_FN(ret, name) \
    JNIEXPORT ret JNICALL \
    Java_com_example_audio_1video_1framework_1demo_NativeEditor_##name

// --- lifetime --------------------------------------------------------------

JNI_FN(jlong, nativeCreate)(JNIEnv* /*env*/, jobject /*self*/) {
    auto* h = new Holder();
    wire_callbacks(h);
    LOGI("nativeCreate -> %p", h);
    return reinterpret_cast<jlong>(h);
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

JNI_FN(void, nativeSetListener)(JNIEnv* env, jobject, jlong handle,
                                jobject listener) {
    auto* h = holder_of(handle);
    if (!h) return;
    std::lock_guard<std::mutex> lk(h->cb_mu);

    if (h->listener) {
        env->DeleteGlobalRef(h->listener);
        h->listener = nullptr;
    }
    if (!listener) {
        h->on_error = h->on_eos = h->on_first_frame = nullptr;
        h->on_export_progress = h->on_export_done = nullptr;
        h->on_reverse_progress = h->on_reverse_done = nullptr;
        h->on_film_anchor = nullptr;
        return;
    }
    h->listener = env->NewGlobalRef(listener);
    jclass cls  = env->GetObjectClass(h->listener);
    h->on_error           = env->GetMethodID(cls, "onError",              "(ILjava/lang/String;)V");
    h->on_eos             = env->GetMethodID(cls, "onEos",                "()V");
    h->on_first_frame     = env->GetMethodID(cls, "onFirstFrameRendered", "()V");
    h->on_export_progress = env->GetMethodID(cls, "onExportProgress",     "(D)V");
    h->on_export_done     = env->GetMethodID(cls, "onExportDone",         "(ZLjava/lang/String;)V");
    h->on_reverse_progress = env->GetMethodID(cls, "onReverseProgress",   "(D)V");
    h->on_reverse_done     = env->GetMethodID(cls, "onReverseDone",       "(ZLjava/lang/String;)V");
    h->on_film_anchor      = env->GetMethodID(cls, "onFilmstripAnchorPresented", "(J)V");
    if (!h->on_error || !h->on_eos || !h->on_first_frame ||
        !h->on_export_progress || !h->on_export_done ||
        !h->on_reverse_progress || !h->on_reverse_done ||
        !h->on_film_anchor) {
        LOGE("listener interface mismatch — some method IDs are null");
    }
}

// --- configuration ---------------------------------------------------------

JNI_FN(jboolean, nativeSetPreviewSurface)(JNIEnv* env, jobject, jlong handle,
                                          jobject surface) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;

    ANativeWindow* new_win = surface
        ? ANativeWindow_fromSurface(env, surface)
        : nullptr;

    // Offer the new window to the editor BEFORE touching our stashed ref. If
    // the editor rejects it (e.g. set_preview_surface after prepare), the old
    // window must stay alive — the editor's GL sink is still rendering to it.
    // Committing first and only releasing the old ref on success avoids leaving
    // the editor with a dangling window when the surface actually changes.
    auto r = h->editor->set_preview_surface(new_win);
    if (!r) {
        LOGE("set_preview_surface failed: %s", r.error().message().c_str());
        if (new_win) ANativeWindow_release(new_win);
        return JNI_FALSE;
    }

    // Accepted: swap in the new ref and drop the old one.
    ANativeWindow* old_win = nullptr;
    {
        std::lock_guard<std::mutex> lk(h->win_mu);
        old_win = h->preview_window;
        h->preview_window = new_win;
    }
    if (old_win) ANativeWindow_release(old_win);
    return JNI_TRUE;
}

// Live-rebind the preview surface on an already-prepared editor (app background→
// foreground, or a media-picker round-trip): Android destroyed + recreated the
// SurfaceView's Surface, so the editor's EGL window surface went stale. Unlike
// nativeSetPreviewSurface this does NOT require a teardown — the GL sink swaps
// its EGL window surface in place on its render thread, keeping the Compositor /
// decoders / timeline / playhead alive (no black gap, no timeline reload). Pass
// a null surface on the destroy callback to detach (stop drawing to a dead
// window) and the new Surface on recreate.
//
// Window lifetime: ANativeWindow_fromSurface() hands us an owned ref. We stash it
// in the Holder for the editor's lifetime of use and release the previous one;
// the GL sink's EGLSurface keeps its OWN reference to whichever window it has
// created a surface against (until the render thread's eglDestroySurface), so
// dropping our old Holder ref here never frees a window still in use.
JNI_FN(jboolean, nativeRebindPreviewSurface)(JNIEnv* env, jobject, jlong handle,
                                             jobject surface) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;

    ANativeWindow* new_win = surface
        ? ANativeWindow_fromSurface(env, surface)
        : nullptr;

    auto r = h->editor->rebind_preview_surface(new_win);
    if (!r) {
        LOGE("rebind_preview_surface failed: %s", r.error().message().c_str());
        if (new_win) ANativeWindow_release(new_win);
        return JNI_FALSE;
    }

    ANativeWindow* old_win = nullptr;
    {
        std::lock_guard<std::mutex> lk(h->win_mu);
        old_win = h->preview_window;
        h->preview_window = new_win;
    }
    if (old_win) ANativeWindow_release(old_win);
    return JNI_TRUE;
}

// Attach the Filmstrip Surface — a SECOND host output window (ADR-0044) beside
// the preview SurfaceView, where the engine's FilmstripRenderer presents tiled
// thumbnails. Mirrors nativeRebindPreviewSurface's window-lifetime handling: we
// own the ANativeWindow ref from fromSurface, hand it to the editor, then swap
// our stashed ref (releasing the old) on success. A null surface detaches
// (Compose surface destroyed). set + rebind share one path — the renderer swaps
// its EGL window on its render thread either way.
JNI_FN(jboolean, nativeSetFilmstripSurface)(JNIEnv* env, jobject, jlong handle,
                                            jint k, jobject surface) {
    auto* h = holder_of(handle);
    if (!h || k < 0 || k >= 4) return JNI_FALSE;

    ANativeWindow* new_win = surface
        ? ANativeWindow_fromSurface(env, surface)
        : nullptr;

    auto r = h->editor->rebind_filmstrip_surface(k, new_win);
    if (!r) {
        LOGW("rebind_filmstrip_surface failed: %s", r.error().message().c_str());
        if (new_win) ANativeWindow_release(new_win);
        return JNI_FALSE;
    }

    ANativeWindow* old_win = nullptr;
    {
        std::lock_guard<std::mutex> lk(h->win_mu);
        old_win = h->filmstrip_window[k];
        h->filmstrip_window[k] = new_win;
    }
    if (old_win) ANativeWindow_release(old_win);
    return JNI_TRUE;
}

// Adds one clip with the given uri + effects. P1 only supports one clip;
// a second call returns NotSupported via the result.
JNI_FN(jboolean, nativeAddClip)(JNIEnv* env, jobject, jlong handle,
                                jstring juri, jobjectArray jeffects) {
    auto* h = holder_of(handle);
    if (!h || !juri) return JNI_FALSE;

    const char* c = env->GetStringUTFChars(juri, nullptr);
    std::string uri = c ? c : "";
    env->ReleaseStringUTFChars(juri, c);

    avf::ClipDescriptor clip;
    clip.source_uri = std::move(uri);
    effects_from_jarray(env, jeffects, clip.effects);

    auto r = h->editor->add_clip(std::move(clip));
    if (!r) {
        LOGE("add_clip failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Adds one clip with explicit trim + timeline placement (issue 0012 multi-clip).
// Times are microseconds; sourceOutUs < 0 means "to the end of the source"
// (only valid for a single-clip timeline). source_in defaults to 0.
JNI_FN(jboolean, nativeAddClipEx)(JNIEnv* env, jobject, jlong handle,
                                  jstring juri, jobjectArray jeffects,
                                  jlong sourceInUs, jlong sourceOutUs,
                                  jlong timelineStartUs) {
    auto* h = holder_of(handle);
    if (!h || !juri) return JNI_FALSE;

    const char* c = env->GetStringUTFChars(juri, nullptr);
    std::string uri = c ? c : "";
    env->ReleaseStringUTFChars(juri, c);

    avf::ClipDescriptor clip;
    clip.source_uri     = std::move(uri);
    clip.source_in      = avf::ClockTime::from_microseconds(sourceInUs < 0 ? 0 : sourceInUs);
    clip.source_out     = sourceOutUs < 0 ? avf::kClockTimeNone
                                          : avf::ClockTime::from_microseconds(sourceOutUs);
    clip.timeline_start = avf::ClockTime::from_microseconds(timelineStartUs < 0 ? 0
                                                                                : timelineStartUs);
    effects_from_jarray(env, jeffects, clip.effects);

    auto r = h->editor->add_clip(std::move(clip));
    if (!r) {
        LOGE("add_clip(ex) failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Adds one clip with the full descriptor (issues 0013/0014/0024 — multi-track
// audio + per-clip gain + per-clip video opacity + per-clip destination
// rectangle). Same as nativeAddClipEx plus:
//   - jtrackId: empty == implicit "track-0"; clips with the same id sequence
//     on the same track and must not overlap; clips on different ids may
//     overlap and are mixed (audio) / composited z-order (video).
//   - jgain:    linear audio gain, 1.0 = unity, 0.0 = mute (no-op for video).
//   - jopacity: video over-blend weight, 1.0 = fully opaque, 0.0 = fully
//     transparent (no-op for audio).
//   - jdstX/Y/W/H: normalised destination rectangle in [0..1] with top-left
//     origin (issue 0024). {0,0,1,1} = full screen (default, identical to
//     pre-0024). The clip's picture is stretched into the rect (no aspect
//     preservation in MVP); ignored on the single-track preview path.
// Stage one Keyframe for the NEXT addClip* (ADR-0033). `channel` is the
// avf::AnimChannel ordinal (0 = Opacity, 1 = Gain); `sourceTimeUs` is the
// Keyframe's source-time; `value` the property value there. Linear interp.
JNI_FN(jboolean, nativeStageKeyframe)(JNIEnv*, jobject, jlong handle,
                                      jint channel, jlong sourceTimeUs,
                                      jfloat value) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    h->staged_keys.push_back({static_cast<int>(channel),
                              static_cast<int64_t>(sourceTimeUs), value});
    return JNI_TRUE;
}

// Stage one per-glyph TextAnim Keyframe for the NEXT addTextClip (issue
// 0038). `channel`: 0=opacity, 1=scale, 2=translate_x, 3=translate_y,
// 4=rotation. Disjoint from the whole-block stageKeyframe staging.
JNI_FN(jboolean, nativeStageTextAnimKeyframe)(JNIEnv*, jobject, jlong handle,
                                              jint channel,
                                              jlong sourceTimeUs,
                                              jfloat value) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    h->staged_text_anim_keys.push_back({static_cast<int>(channel),
                                         static_cast<int64_t>(sourceTimeUs),
                                         value});
    return JNI_TRUE;
}

// Stage the stagger_step (microseconds) for the NEXT addTextClip (issue
// 0038). 0 (default) ⇒ every glyph evaluates its curves at the same
// clip-relative time (lockstep).
JNI_FN(jboolean, nativeStageTextAnimStaggerStep)(JNIEnv*, jobject, jlong handle,
                                                 jlong stepUs) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    h->staged_text_anim_stagger_us = static_cast<int64_t>(stepUs);
    return JNI_TRUE;
}

JNI_FN(jboolean, nativeAddClipFull)(JNIEnv* env, jobject, jlong handle,
                                    jstring jid,
                                    jstring juri, jobjectArray jeffects,
                                    jlong sourceInUs, jlong sourceOutUs,
                                    jlong timelineStartUs,
                                    jstring jtrackId,
                                    jfloat jgain, jfloat jopacity,
                                    jfloat jdstX, jfloat jdstY,
                                    jfloat jdstW, jfloat jdstH,
                                    jdouble jspeed, jboolean jpitchFollow,
                                    jlong jfreezeDurationUs,
                                    jboolean jreversed,
                                    jfloat jscale, jfloat jtranslateX,
                                    jfloat jtranslateY, jfloat jrotationDeg) {
    auto* h = holder_of(handle);
    if (!h || !juri) return JNI_FALSE;

    const char* c = env->GetStringUTFChars(juri, nullptr);
    std::string uri = c ? c : "";
    env->ReleaseStringUTFChars(juri, c);

    std::string clip_id;
    if (jid) {
        const char* ic = env->GetStringUTFChars(jid, nullptr);
        clip_id = ic ? ic : "";
        env->ReleaseStringUTFChars(jid, ic);
    }

    std::string track_id;
    if (jtrackId) {
        const char* tc = env->GetStringUTFChars(jtrackId, nullptr);
        track_id = tc ? tc : "";
        env->ReleaseStringUTFChars(jtrackId, tc);
    }

    avf::ClipDescriptor clip;
    clip.id             = std::move(clip_id);   // Clip Identity (ADR-0002 demo)
    clip.track_id       = std::move(track_id);
    clip.source_uri     = std::move(uri);
    consume_staged_keyframes(h, clip);
    clip.source_in      = avf::ClockTime::from_microseconds(sourceInUs < 0 ? 0 : sourceInUs);
    clip.source_out     = sourceOutUs < 0 ? avf::kClockTimeNone
                                          : avf::ClockTime::from_microseconds(sourceOutUs);
    clip.timeline_start = avf::ClockTime::from_microseconds(timelineStartUs < 0 ? 0
                                                                                : timelineStartUs);
    clip.gain           = jgain;
    clip.opacity        = jopacity;
    clip.dst_rect.x     = jdstX;
    clip.dst_rect.y     = jdstY;
    clip.dst_rect.w     = jdstW;
    clip.dst_rect.h     = jdstH;
    clip.speed          = jspeed;  // per-clip Speed (ADR-0017); clamped in prepare
    clip.pitch_follow   = (jpitchFollow == JNI_TRUE);  // 声音变调 (M1-03)
    // Still clip stored duration (ADR-0032 Freeze): > 0 makes this a Freeze clip
    // holding the frame at source_in for this duration; source_out / speed are
    // ignored. (The generalized field also backs Text Clips, ADR-0036.)
    clip.still_duration = jfreezeDurationUs > 0
                              ? avf::ClockTime::from_microseconds(jfreezeDurationUs)
                              : avf::kClockTimeNone;
    // Reverse (倒放, ADR-0031): play this clip's span backwards via a reversed
    // rendition (materialize_reversals must run before prepare).
    clip.reversed       = (jreversed == JNI_TRUE);
    // Static Layout transform (剪映 基础变换, ADR-0034 / ADR-0003 demo): the
    // canvas-manipulated scale/translate/rotation, carried as scalars so the
    // live set_clip_transform fast-path (which mutates the same scalars) stays
    // authoritative. Keyframe animation is a disjoint future feature.
    clip.scale          = jscale;
    clip.translate_x    = jtranslateX;
    clip.translate_y    = jtranslateY;
    clip.rotation_deg   = jrotationDeg;
    effects_from_jarray(env, jeffects, clip.effects);

    auto r = h->editor->add_clip(std::move(clip));
    if (!r) {
        LOGE("add_clip(full) failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Live-set one clip's static Layout transform by Clip Identity WITHOUT a
// reconcile/rebuild (ADR-0003 demo: canvas direct manipulation). The host
// streams this per gesture-move so the clip tracks the finger; it commits the
// final value into its own immutable timeline on gesture end (no rebuild — the
// value is already live). Returns false if not prepared or no live clip has id.
JNI_FN(jboolean, nativeSetClipTransform)(JNIEnv* env, jobject, jlong handle,
                                         jstring jid, jfloat jscale,
                                         jfloat jtranslateX, jfloat jtranslateY,
                                         jfloat jrotationDeg) {
    auto* h = holder_of(handle);
    if (!h || !jid) return JNI_FALSE;
    const char* ic = env->GetStringUTFChars(jid, nullptr);
    std::string id = ic ? ic : "";
    env->ReleaseStringUTFChars(jid, ic);
    if (id.empty()) return JNI_FALSE;
    auto r = h->editor->set_clip_transform(id, jscale, jtranslateX, jtranslateY,
                                           jrotationDeg);
    if (!r) {
        LOGE("set_clip_transform failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Live-set one Text Clip's STYLE by Clip Identity WITHOUT a reconcile/rebuild
// (剪映 实时调样式 热路径; sibling of nativeSetClipTransform). The host streams
// this per slider-move so the look tracks the finger; it reconciles only on
// commit (to settle dst for size-affecting fields + one undo). `fillRgba` is
// 0xRRGGBBAA (long to carry the top bit); `jstyle` carries the rest of the
// style. Returns false if not prepared or no live Text Clip carries `id`.
JNI_FN(jboolean, nativeSetClipTextStyle)(JNIEnv* env, jobject, jlong handle,
                                         jstring jid, jlong jfillRgba,
                                         jobject jstyle,
                                         jfloat jdstX, jfloat jdstY,
                                         jfloat jdstW, jfloat jdstH) {
    auto* h = holder_of(handle);
    if (!h || !jid) return JNI_FALSE;
    const char* ic = env->GetStringUTFChars(jid, nullptr);
    std::string id = ic ? ic : "";
    env->ReleaseStringUTFChars(jid, ic);
    if (id.empty()) return JNI_FALSE;
    // Marshal the Java TextStyle into a style-only TextSpec (content/size/font
    // are left default; the engine copies STYLE fields only, keeping the live
    // clip's content/size). Reuses the exact same mapping as nativeAddTextClip.
    avf::TextSpec style;
    style.fill_rgba = static_cast<std::uint32_t>(jfillRgba);
    apply_text_style(env, jstyle, style);
    auto r = h->editor->set_clip_text_style(id, style, jdstX, jdstY, jdstW, jdstH);
    if (!r) {
        LOGE("set_clip_text_style failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Registers the default font (in-memory TTF/OTF) used to rasterize Text Clips
// (ADR-0036). Pass the raw font bytes (e.g. read from an APK asset). Must be
// called before prepare() if the timeline has Text Clips.
JNI_FN(jboolean, nativeSetDefaultFont)(JNIEnv* env, jobject, jlong handle,
                                       jbyteArray jbytes) {
    auto* h = holder_of(handle);
    if (!h || !jbytes) return JNI_FALSE;
    const jsize n = env->GetArrayLength(jbytes);
    if (n <= 0) return JNI_FALSE;
    std::vector<unsigned char> bytes(static_cast<size_t>(n));
    env->GetByteArrayRegion(jbytes, 0, n,
                            reinterpret_cast<jbyte*>(bytes.data()));
    auto r = h->editor->set_default_font(std::move(bytes));
    if (!r) {
        LOGE("set_default_font failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Adds a Text Clip (ADR-0036): a still clip whose picture is rasterized styled
// text (a Text Pass), silent, occupying `durationUs` on a video track. No
// source media. `content` is UTF-8; `sizeFrac` is the type size as a fraction of
// the canvas HEIGHT; `fillRgba` is 0xRRGGBBAA (passed as a long to carry the top
// bit). dst_{x,y,w,h} place the text box on the canvas ({0,0,1,1} = full).
JNI_FN(jboolean, nativeAddTextClip)(JNIEnv* env, jobject, jlong handle,
                                    jstring jid,
                                    jstring jcontent, jstring jtrackId,
                                    jlong timelineStartUs, jlong durationUs,
                                    jfloat jsize, jlong jfillRgba,
                                    jfloat jdstX, jfloat jdstY,
                                    jfloat jdstW, jfloat jdstH,
                                    jobject jstyle,
                                    jfloat jscale, jfloat jtranslateX,
                                    jfloat jtranslateY, jfloat jrotationDeg) {
    auto* h = holder_of(handle);
    if (!h || !jcontent) return JNI_FALSE;

    const char* cc = env->GetStringUTFChars(jcontent, nullptr);
    std::string content = cc ? cc : "";
    env->ReleaseStringUTFChars(jcontent, cc);
    if (content.empty()) return JNI_FALSE;

    std::string clip_id;
    if (jid) {
        const char* ic = env->GetStringUTFChars(jid, nullptr);
        clip_id = ic ? ic : "";
        env->ReleaseStringUTFChars(jid, ic);
    }

    std::string track_id;
    if (jtrackId) {
        const char* tc = env->GetStringUTFChars(jtrackId, nullptr);
        track_id = tc ? tc : "";
        env->ReleaseStringUTFChars(jtrackId, tc);
    }

    avf::ClipDescriptor clip;
    clip.id             = std::move(clip_id);   // Clip Identity (ADR-0002 demo)
    clip.track_id       = std::move(track_id);
    clip.timeline_start = avf::ClockTime::from_microseconds(
        timelineStartUs < 0 ? 0 : timelineStartUs);
    clip.still_duration = durationUs > 0
                              ? avf::ClockTime::from_microseconds(durationUs)
                              : avf::kClockTimeNone;
    clip.text.content   = std::move(content);
    clip.text.size      = jsize > 0.0f ? jsize : 0.08f;
    clip.text.fill_rgba = static_cast<std::uint32_t>(jfillRgba);
    apply_text_style(env, jstyle, clip.text);
    clip.dst_rect.x     = jdstX;
    clip.dst_rect.y     = jdstY;
    clip.dst_rect.w     = jdstW;
    clip.dst_rect.h     = jdstH;
    // Static Layout transform (剪映 基础变换, ADR-0003 demo Phase 2): a Text Clip
    // is canvas-manipulated like any other clip, so its scalars must persist
    // across rebuild/reconcile or the box would snap back to identity. The live
    // set_clip_transform fast-path mutates these same scalars by Clip Identity.
    clip.scale          = jscale;
    clip.translate_x    = jtranslateX;
    clip.translate_y    = jtranslateY;
    clip.rotation_deg   = jrotationDeg;

    // Drain any staged Keyframes into the Text Clip's animated_properties, so a
    // Text Clip animates like any other clip (ADR-0033/0036). For a still clip the
    // engine evaluates these curves in clip-relative timeline-time, so a Keyframe
    // staged at t ms plays at t ms into the overlay's span (entrance animations).
    consume_staged_keyframes(h, clip);
    // Per-glyph stagger animation (issue 0038): disjoint staging, lands on
    // clip.text_anim. Empty staging ⇒ static cache fast path (ADR-0036 §8).
    consume_staged_text_anim(h, clip);

    auto r = h->editor->add_clip(std::move(clip));
    if (!r) {
        LOGE("add_clip(text) failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Adds an Image Clip (CONTEXT "Image Clip"): a still clip whose picture is the
// decoded image file `juri` (the still-clip twin of nativeAddTextClip). No media
// source — the native Image Pass decodes the file — so it holds one picture for
// `durationUs`. Layout transform scalars persist across rebuild/reconcile, like
// the Text Clip, so a canvas-manipulated Image Clip keeps its transform.
JNI_FN(jboolean, nativeAddImageClip)(JNIEnv* env, jobject, jlong handle,
                                     jstring jid,
                                     jstring juri, jstring jtrackId,
                                     jlong timelineStartUs, jlong durationUs,
                                     jfloat jopacity, jobjectArray jeffects,
                                     jfloat jdstX, jfloat jdstY,
                                     jfloat jdstW, jfloat jdstH,
                                     jfloat jscale, jfloat jtranslateX,
                                     jfloat jtranslateY, jfloat jrotationDeg) {
    auto* h = holder_of(handle);
    if (!h || !juri) return JNI_FALSE;

    const char* uc = env->GetStringUTFChars(juri, nullptr);
    std::string uri = uc ? uc : "";
    env->ReleaseStringUTFChars(juri, uc);
    if (uri.empty()) return JNI_FALSE;

    std::string clip_id;
    if (jid) {
        const char* ic = env->GetStringUTFChars(jid, nullptr);
        clip_id = ic ? ic : "";
        env->ReleaseStringUTFChars(jid, ic);
    }

    std::string track_id;
    if (jtrackId) {
        const char* tc = env->GetStringUTFChars(jtrackId, nullptr);
        track_id = tc ? tc : "";
        env->ReleaseStringUTFChars(jtrackId, tc);
    }

    avf::ClipDescriptor clip;
    clip.id             = std::move(clip_id);   // Clip Identity (ADR-0002 demo)
    clip.track_id       = std::move(track_id);
    clip.timeline_start = avf::ClockTime::from_microseconds(
        timelineStartUs < 0 ? 0 : timelineStartUs);
    clip.still_duration = durationUs > 0
                              ? avf::ClockTime::from_microseconds(durationUs)
                              : avf::kClockTimeNone;
    clip.image.uri      = std::move(uri);   // Image Pass decodes this file
    clip.opacity        = jopacity;
    effects_from_jarray(env, jeffects, clip.effects);
    clip.dst_rect.x     = jdstX;
    clip.dst_rect.y     = jdstY;
    clip.dst_rect.w     = jdstW;
    clip.dst_rect.h     = jdstH;
    // Static Layout transform (剪映 基础变换, ADR-0003): persisted so a canvas-
    // manipulated Image Clip survives rebuild/reconcile. The live
    // set_clip_transform fast-path mutates these same scalars by Clip Identity.
    clip.scale          = jscale;
    clip.translate_x    = jtranslateX;
    clip.translate_y    = jtranslateY;
    clip.rotation_deg   = jrotationDeg;
    consume_staged_keyframes(h, clip);

    auto r = h->editor->add_clip(std::move(clip));
    if (!r) {
        LOGE("add_clip(image) failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Measure a Text Clip's rendered picture size in px (ADR-0003 demo Phase 2): the
// ink-expanded Text Pass output texture for this content+style on a canvasW×
// canvasH canvas. Used by the host to size the canvas selection box so it hugs
// the text (the box geometry needs the source pixel dims, like a video clip).
// Returns the dims packed as ((width << 32) | height); -1 on failure.
JNI_FN(jlong, nativeMeasureText)(JNIEnv* env, jobject, jlong handle,
                                 jstring jcontent, jfloat jsize, jobject jstyle,
                                 jint canvasW, jint canvasH) {
    auto* h = holder_of(handle);
    if (!h || !jcontent) return -1;
    const char* cc = env->GetStringUTFChars(jcontent, nullptr);
    std::string content = cc ? cc : "";
    env->ReleaseStringUTFChars(jcontent, cc);
    if (content.empty()) return -1;

    avf::TextSpec spec;
    spec.content = std::move(content);
    spec.size    = jsize > 0.0f ? jsize : 0.08f;
    apply_text_style(env, jstyle, spec);

    auto r = h->editor->measure_text(spec, canvasW, canvasH);
    if (!r) {
        LOGE("measure_text failed: %s", r.error().message().c_str());
        return -1;
    }
    const std::uint64_t w = static_cast<std::uint32_t>(r.value().width);
    const std::uint64_t hgt = static_cast<std::uint32_t>(r.value().height);
    return static_cast<jlong>((w << 32) | hgt);
}

// Adds a time-ranged Effect Track span (issues 0017 / 0018 / 0019): while the
// playhead is inside [startMs, endMs) `jeffect` re-processes either the whole
// composite (Scope = global) or one specific track's picture pre-composite
// (Scope = track:<id>). `jtrackId` names the OWNING effect track (auto-
// declared if absent); `jtargetTrackId` selects the Scope — empty / null →
// global; non-empty → must reference a declared media track. Times are ms.
JNI_FN(jboolean, nativeAddEffectSpan)(JNIEnv* env, jobject, jlong handle,
                                      jstring jtrackId, jobject jeffect,
                                      jlong startMs, jlong endMs,
                                      jstring jtargetTrackId, jstring jspanId) {
    auto* h = holder_of(handle);
    if (!h || !jeffect) return JNI_FALSE;

    std::string track_id;
    if (jtrackId) {
        const char* tc = env->GetStringUTFChars(jtrackId, nullptr);
        track_id = tc ? tc : "";
        env->ReleaseStringUTFChars(jtrackId, tc);
    }

    std::string target_track_id;
    if (jtargetTrackId) {
        const char* tc = env->GetStringUTFChars(jtargetTrackId, nullptr);
        target_track_id = tc ? tc : "";
        env->ReleaseStringUTFChars(jtargetTrackId, tc);
    }

    std::string span_id;
    if (jspanId) {
        const char* sc = env->GetStringUTFChars(jspanId, nullptr);
        span_id = sc ? sc : "";
        env->ReleaseStringUTFChars(jspanId, sc);
    }

    avf::EffectInstance effect;
    if (!effect_instance_from_jobject(env, jeffect, effect) ||
        effect.name.empty()) {
        LOGE("addEffectSpan: failed to decode EffectInstance");
        return JNI_FALSE;
    }

    auto r = h->editor->add_effect_span(
        track_id, std::move(effect),
        avf::ClockTime::from_milliseconds(startMs),
        avf::ClockTime::from_milliseconds(endMs),
        target_track_id, span_id);
    if (!r) {
        LOGE("add_effect_span failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Hot 强度 setter for one Effect Segment (ADR-0046): overwrite `jkey`'s value on
// the span named by `jspanId`, live, no rebuild. `jvalue` is a 1..4-float array
// (float / vec2 / vec3 / vec4 / color), matching EffectInstance's param shape.
JNI_FN(jboolean, nativeSetEffectSpanParam)(JNIEnv* env, jobject, jlong handle,
                                           jstring jspanId, jstring jkey,
                                           jfloatArray jvalue) {
    auto* h = holder_of(handle);
    if (!h || !jspanId || !jkey || !jvalue) return JNI_FALSE;

    std::string span_id;
    { const char* s = env->GetStringUTFChars(jspanId, nullptr);
      span_id = s ? s : ""; env->ReleaseStringUTFChars(jspanId, s); }
    std::string key;
    { const char* s = env->GetStringUTFChars(jkey, nullptr);
      key = s ? s : ""; env->ReleaseStringUTFChars(jkey, s); }

    const jsize n = env->GetArrayLength(jvalue);
    if (n < 1 || n > 4) return JNI_FALSE;
    float buf[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    env->GetFloatArrayRegion(jvalue, 0, n, buf);
    avf::ParamValue pv;
    switch (n) {
        case 1: pv = avf::ParamValue::make_float(buf[0]); break;
        case 2: pv = avf::ParamValue::make_vec2(buf[0], buf[1]); break;
        case 3: pv = avf::ParamValue::make_vec3(buf[0], buf[1], buf[2]); break;
        default: pv = avf::ParamValue::make_vec4(buf[0], buf[1], buf[2], buf[3]);
                 break;
    }

    auto r = h->editor->set_effect_span_param(span_id, key, pv);
    if (!r) {
        LOGE("set_effect_span_param failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Adds a boundary Transition (ADR-0029/0030) between two adjacent clips on ONE
// track. `jtrackId` names the track (empty / null == implicit "track-0");
// `afterClipIndex` is the OUTGOING clip's index within that track's clips
// ordered by timeline_start (the transition sits on its boundary with the
// next clip). `jname` is the Transition Definition name (one of
// available_transitions(), e.g. "dissolve", "wipe-right"). `durationMs` is the
// window width straddling the boundary (D/2 on each side). The full
// abut/fit/overrun validation runs at prepare() / start_export() against the
// resolved clip set, so a bad pairing fails there with a reason rather than here.
JNI_FN(jboolean, nativeAddTransition)(JNIEnv* env, jobject, jlong handle,
                                      jstring jtrackId, jint afterClipIndex,
                                      jstring jname, jlong durationMs) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;

    std::string track_id;
    if (jtrackId) {
        const char* tc = env->GetStringUTFChars(jtrackId, nullptr);
        track_id = tc ? tc : "";
        env->ReleaseStringUTFChars(jtrackId, tc);
    }

    std::string name;
    if (jname) {
        const char* nc = env->GetStringUTFChars(jname, nullptr);
        name = nc ? nc : "";
        env->ReleaseStringUTFChars(jname, nc);
    }

    auto r = h->editor->add_transition(
        track_id,
        static_cast<std::size_t>(afterClipIndex < 0 ? 0 : afterClipIndex),
        avf::TransitionInstance(name),
        avf::ClockTime::from_milliseconds(durationMs));
    if (!r) {
        LOGE("add_transition failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Live-set one Boundary Transition's window width by identity WITHOUT a
// reconcile/rebuild (剪映 转场时长 热路径; sibling of nativeSetClipTransform). The
// host streams this per slider-move so the transition tracks the finger; it
// reconciles only on commit (one undo). Returns false if not prepared or no
// live transition matches (caller falls back to a warm reconcile).
JNI_FN(jboolean, nativeSetTransitionDuration)(JNIEnv* env, jobject, jlong handle,
                                              jstring jtrackId, jint afterClipIndex,
                                              jlong durationMs) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;

    std::string track_id;
    if (jtrackId) {
        const char* tc = env->GetStringUTFChars(jtrackId, nullptr);
        track_id = tc ? tc : "";
        env->ReleaseStringUTFChars(jtrackId, tc);
    }

    auto r = h->editor->set_transition_duration(
        track_id,
        static_cast<std::size_t>(afterClipIndex < 0 ? 0 : afterClipIndex),
        avf::ClockTime::from_milliseconds(durationMs));
    if (!r) {
        LOGE("set_transition_duration failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// --- control ---------------------------------------------------------------

#define SIMPLE_CTRL(name, method)                                          \
JNI_FN(jboolean, name)(JNIEnv*, jobject, jlong handle) {                   \
    auto* h = holder_of(handle);                                           \
    if (!h) return JNI_FALSE;                                              \
    auto r = h->editor->method();                                          \
    if (!r) {                                                              \
        LOGW(#method " failed: %s", r.error().message().c_str());          \
        return JNI_FALSE;                                                  \
    }                                                                      \
    return JNI_TRUE;                                                       \
}

// Unified timeline API (ADR-0004): {prepare, play, pause, seek, step}.
SIMPLE_CTRL(nativePlay,  play)
SIMPLE_CTRL(nativePause, pause)
// Timeline Reconcile (ADR-0002 demo): clear_clips() drops the authored timeline
// so the host can re-add the whole desired set with stable Clip Identities;
// reconcile() then warm-applies it in place (no Editor teardown / surface
// re-handshake), landing paused on the prior playhead.
SIMPLE_CTRL(nativeClearClips, clear_clips)
#undef SIMPLE_CTRL

// reconcile() lands paused on the HOST's authoritative playhead (negative ms =
// none → engine keeps its own last-applied cursor). The host cursor can sit
// ahead of the engine's last presented frame after an interactive scrub, so it
// must drive the landing — otherwise the preview jumps backwards onto a stale
// clip (e.g. a text overlay that ended before the real cursor).
JNI_FN(jboolean, nativeReconcile)(JNIEnv*, jobject, jlong handle,
                                  jlong playhead_ms) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    avf::ClockTime playhead = playhead_ms < 0
                                  ? avf::kClockTimeNone
                                  : avf::ClockTime::from_milliseconds(playhead_ms);
    auto r = h->editor->reconcile(playhead);
    if (!r) {
        LOGW("reconcile failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// Frame-step while paused (issue 0007): step(+n) forward, step(-n) backward.
JNI_FN(jboolean, nativeStep)(JNIEnv*, jobject, jlong handle, jint frames) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    auto r = h->editor->step(static_cast<int>(frames));
    if (!r) {
        LOGW("step(%d) failed: %s", static_cast<int>(frames),
             r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNI_FN(jboolean, nativeSetProjectFps)(JNIEnv*, jobject, jlong handle, jint fps) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    auto r = h->editor->set_project_fps(static_cast<int>(fps));
    if (!r) {
        LOGW("set_project_fps(%d) failed: %s", static_cast<int>(fps),
             r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNI_FN(jboolean, nativeSetProjectResolution)(
        JNIEnv*, jobject, jlong handle, jint width, jint height) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    // 画布比例 (ADR-0016): on a prepared editor this pushes live into the Compositor
    // (rebuilds only the FBO); before prepare it just records the canvas.
    auto r = h->editor->set_project_resolution(
        static_cast<int>(width), static_cast<int>(height));
    if (!r) {
        LOGW("set_project_resolution(%dx%d) failed: %s", static_cast<int>(width),
             static_cast<int>(height), r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// --- timeline preview (ADR-0004: prepare() + frame-accurate seek()) --------
//
// prepare() builds the lean preview graph (audio master clock + GL sink for
// presentation only) and spins up the timeline worker, which presents the
// first frame at the clip's t_start. seek() then drives that worker to any
// position; every seek lands on the exact frame via TrackSource.
JNI_FN(jboolean, nativePrepare)(JNIEnv*, jobject, jlong handle) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    auto r = h->editor->prepare();
    if (!r) {
        LOGW("prepare failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNI_FN(jboolean, nativeSeek)(JNIEnv*, jobject, jlong handle, jlong position_ms,
                             jboolean interactive) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    auto r = h->editor->seek(avf::ClockTime::from_milliseconds(position_ms),
                             interactive == JNI_TRUE);
    if (!r) {
        LOGW("seek(%lld) failed: %s", static_cast<long long>(position_ms),
             r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNI_FN(jlong, nativeDurationMs)(JNIEnv*, jobject, jlong handle) {
    auto* h = holder_of(handle);
    if (!h) return -1;
    avf::ClockTime d = h->editor->duration();
    if (!d.is_valid()) return -1;
    return static_cast<jlong>(d.nanoseconds() / 1'000'000);
}

// Current playhead in ms, or -1 before the first frame lands. Cheap pull —
// UI is expected to poll this on a ~200ms tick to drive the progress bar.
JNI_FN(jlong, nativePositionMs)(JNIEnv*, jobject, jlong handle) {
    auto* h = holder_of(handle);
    if (!h) return -1;
    avf::ClockTime p = h->editor->position();
    if (!p.is_valid()) return -1;
    return static_cast<jlong>(p.nanoseconds() / 1'000'000);
}

// --- Scrub Cache count (ADR-0013/0014/0015) --------------------------------
//
// The Scrub Cache is filled entirely in the C++ core now (ADR-0014 GPU
// downscale + ADR-0015 sliding window); the demo just reads back the resident
// count for telemetry / cold-start verification.

JNI_FN(jlong, nativeScrubProxyCount)(JNIEnv*, jobject, jlong handle) {
    auto* h = holder_of(handle);
    if (!h) return 0;
    return static_cast<jlong>(h->editor->scrub_proxy_count());
}

// --- Timeline Filmstrip view (ADR-0044) ------------------------------------
//
// Report the currently VISIBLE timeline range + zoom so the engine fills each
// track's Filmstrip Cache at the matching Thumbnail Ladder rung. Fill-only —
// presenting thumbnails into a Filmstrip Surface is a separate call. The host
// debounces pan/zoom before calling this.
JNI_FN(jboolean, nativeSetFilmstripView)(JNIEnv*, jobject, jlong handle,
                                         jlong visibleLoMs, jlong visibleHiMs,
                                         jdouble pxPerSec) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    auto r = h->editor->set_filmstrip_view(
        avf::ClockTime::from_milliseconds(visibleLoMs),
        avf::ClockTime::from_milliseconds(visibleHiMs),
        static_cast<double>(pxPerSec));
    if (!r) {
        LOGW("set_filmstrip_view failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// ADR-0044 (double-buffer anchor): set Filmstrip Anchor (µs) for double-buffer
// target `k` (0/1). The host renders the next anchor into the SPARE surface and
// swaps it in flash-free once onFilmstripAnchorPresented fires.
JNI_FN(jboolean, nativeSetFilmstripAnchor)(JNIEnv*, jobject, jlong handle,
                                           jint k, jlong centerUs) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    auto r = h->editor->set_filmstrip_anchor(
        static_cast<int>(k), avf::ClockTime::from_microseconds(centerUs));
    return r ? JNI_TRUE : JNI_FALSE;
}

// ADR-0044 addendum (剪映 跟手): push a live trim PREVIEW for `clipId` while the
// host drags a handle so the Filmstrip band follows the finger. active=false (or
// the drag's commit → reconcile) clears it. sourceOutUs/stillDurationUs < 0 mean
// "none" (a normal clip has no still_duration; a Freeze/Image ignores source_out).
JNI_FN(jboolean, nativeSetFilmstripTrim)(JNIEnv* env, jobject, jlong handle,
                                         jstring jclipId, jboolean active,
                                         jlong startUs, jlong sourceInUs,
                                         jlong sourceOutUs, jlong stillDurationUs,
                                         jdouble speed) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    std::string clipId;
    if (jclipId) {
        if (const char* c = env->GetStringUTFChars(jclipId, nullptr)) {
            clipId = c;
            env->ReleaseStringUTFChars(jclipId, c);
        }
    }
    auto us_or_none = [](jlong v) {
        return v >= 0 ? avf::ClockTime::from_microseconds(v) : avf::kClockTimeNone;
    };
    auto r = h->editor->set_filmstrip_trim(
        clipId, active == JNI_TRUE,
        avf::ClockTime::from_microseconds(startUs < 0 ? 0 : startUs),
        avf::ClockTime::from_microseconds(sourceInUs < 0 ? 0 : sourceInUs),
        us_or_none(sourceOutUs), us_or_none(stillDurationUs),
        static_cast<double>(speed));
    return r ? JNI_TRUE : JNI_FALSE;
}

// ADR-0044 addendum (Overlay Filmstrip Band): declare the overlay-lane rows the
// single Overlay band (k=2,3) tiles into. Parallel arrays: trackIds[i] gets row
// [ys[i], ys[i]+hs[i]) in Overlay-Surface pixels. One band covers all lanes.
JNI_FN(jboolean, nativeSetFilmstripOverlayLayout)(JNIEnv* env, jobject, jlong handle,
                                                  jobjectArray trackIds,
                                                  jfloatArray ys, jfloatArray hs) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    std::vector<avf::Editor::FilmstripOverlayLane> lanes;
    if (trackIds && ys && hs) {
        const jsize n = env->GetArrayLength(trackIds);
        const jsize ny = env->GetArrayLength(ys);
        const jsize nh = env->GetArrayLength(hs);
        const jsize cnt = std::min(n, std::min(ny, nh));
        jfloat* yp = env->GetFloatArrayElements(ys, nullptr);
        jfloat* hp = env->GetFloatArrayElements(hs, nullptr);
        lanes.reserve(static_cast<size_t>(cnt));
        for (jsize i = 0; i < cnt; ++i) {
            auto js = reinterpret_cast<jstring>(env->GetObjectArrayElement(trackIds, i));
            std::string id;
            if (js) {
                if (const char* c = env->GetStringUTFChars(js, nullptr)) {
                    id = c;
                    env->ReleaseStringUTFChars(js, c);
                }
                env->DeleteLocalRef(js);
            }
            avf::Editor::FilmstripOverlayLane ln;
            ln.track_id = std::move(id);
            ln.y = yp ? yp[i] : 0.0f;
            ln.h = hp ? hp[i] : 0.0f;
            lanes.push_back(std::move(ln));
        }
        if (yp) env->ReleaseFloatArrayElements(ys, yp, JNI_ABORT);
        if (hp) env->ReleaseFloatArrayElements(hs, hp, JNI_ABORT);
    }
    auto r = h->editor->set_filmstrip_overlay_layout(lanes);
    return r ? JNI_TRUE : JNI_FALSE;
}

// --- export (ADR-0009 lockstep mp4) ----------------------------------------
//
// Kicks off the modal A/V export. start_export() flattens the clip descriptors,
// tears down any live preview timeline, and runs the lockstep loops (video
// frame-grid + audio block-grid) on the export worker. Both encoder src pads
// feed a single multi-pad muxer that interleaves by PTS. Progress / done fire
// on avf's notify thread (the Editor marshals them there), so we attach a
// JNIEnv per call and hop to the listener; the Java side then marshals onto
// the UI thread.
JNI_FN(jboolean, nativeStartExport)(JNIEnv* env, jobject, jlong handle,
                                    jstring jurl, jstring jcodec,
                                    jint width, jint height, jint fps,
                                    jint videoBitrate) {
    auto* h = holder_of(handle);
    if (!h || !jurl) return JNI_FALSE;

    avf::ExportConfig cfg;
    if (const char* c = env->GetStringUTFChars(jurl, nullptr)) {
        cfg.output_url = c;
        env->ReleaseStringUTFChars(jurl, c);
    }
    if (jcodec) {
        if (const char* c = env->GetStringUTFChars(jcodec, nullptr)) {
            if (*c) cfg.video_encoder = c;
            env->ReleaseStringUTFChars(jcodec, c);
        }
    }
    if (width  > 0) cfg.width         = width;
    if (height > 0) cfg.height        = height;
    if (fps    > 0) cfg.framerate     = fps;
    if (videoBitrate > 0) cfg.video_bitrate = videoBitrate;

    auto r = h->editor->start_export(
        std::move(cfg),
        [h](double p) {
            avf::android::EnvAttacher att;
            if (!att.ok()) return;
            std::lock_guard<std::mutex> lk(h->cb_mu);
            if (!h->listener || !h->on_export_progress) return;
            att.env()->CallVoidMethod(h->listener, h->on_export_progress,
                                      static_cast<jdouble>(p));
        },
        [h](bool ok_done, const std::string& msg) {
            avf::android::EnvAttacher att;
            if (!att.ok()) return;
            std::lock_guard<std::mutex> lk(h->cb_mu);
            if (!h->listener || !h->on_export_done) return;
            jstring jmsg = att.env()->NewStringUTF(msg.c_str());
            att.env()->CallVoidMethod(h->listener, h->on_export_done,
                                      ok_done ? JNI_TRUE : JNI_FALSE, jmsg);
            att.env()->DeleteLocalRef(jmsg);
        });
    if (!r) {
        LOGE("start_export failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// --- Reverse (倒放, ADR-0031) ----------------------------------------------

JNI_FN(jboolean, nativeSetWorkDir)(JNIEnv* env, jobject, jlong handle,
                                   jstring jdir) {
    auto* h = holder_of(handle);
    if (!h || !jdir) return JNI_FALSE;
    std::string dir;
    if (const char* c = env->GetStringUTFChars(jdir, nullptr)) {
        dir = c;
        env->ReleaseStringUTFChars(jdir, c);
    }
    auto r = h->editor->set_work_dir(std::move(dir));
    if (!r) {
        LOGE("set_work_dir failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNI_FN(jboolean, nativeMaterializeReversals)(JNIEnv* env, jobject, jlong handle) {
    auto* h = holder_of(handle);
    if (!h) return JNI_FALSE;
    auto r = h->editor->materialize_reversals(
        [h](double p) {
            avf::android::EnvAttacher att;
            if (!att.ok()) return;
            std::lock_guard<std::mutex> lk(h->cb_mu);
            if (!h->listener || !h->on_reverse_progress) return;
            att.env()->CallVoidMethod(h->listener, h->on_reverse_progress,
                                      static_cast<jdouble>(p));
        },
        [h](bool ok_done, const std::string& msg) {
            avf::android::EnvAttacher att;
            if (!att.ok()) return;
            std::lock_guard<std::mutex> lk(h->cb_mu);
            if (!h->listener || !h->on_reverse_done) return;
            jstring jmsg = att.env()->NewStringUTF(msg.c_str());
            att.env()->CallVoidMethod(h->listener, h->on_reverse_done,
                                      ok_done ? JNI_TRUE : JNI_FALSE, jmsg);
            att.env()->DeleteLocalRef(jmsg);
        });
    if (!r) {
        LOGE("materialize_reversals failed: %s", r.error().message().c_str());
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

// --- queries ---------------------------------------------------------------

// Returns the list of built-in effect names as a String[]. Cheap enough
// to construct a transient Editor here — available_effects() just walks
// a static table inside the Android plugin.
JNI_FN(jobjectArray, nativeAvailableEffects)(JNIEnv* env, jclass /*clazz*/) {
    avf::Editor e;
    auto names = e.available_effects();
    jclass str_cls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(names.size()),
                                           str_cls, nullptr);
    for (jsize i = 0; i < static_cast<jsize>(names.size()); ++i) {
        jstring s = env->NewStringUTF(names[static_cast<size_t>(i)].c_str());
        env->SetObjectArrayElement(arr, i, s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

// Returns the built-in Transition Definition names as a String[] (ADR-0030),
// mirroring nativeAvailableEffects. The demo picker lists exactly these.
JNI_FN(jobjectArray, nativeAvailableTransitions)(JNIEnv* env, jclass /*clazz*/) {
    avf::Editor e;
    auto names = e.available_transitions();
    jclass str_cls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(names.size()),
                                           str_cls, nullptr);
    for (jsize i = 0; i < static_cast<jsize>(names.size()); ++i) {
        jstring s = env->NewStringUTF(names[static_cast<size_t>(i)].c_str());
        env->SetObjectArrayElement(arr, i, s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

// --- Face-landmark bring-up smoke test (ADR-0049) -------------------------

// Builds the LiteRT face-landmark detector from the model bytes, then runs a
// handful of inferences on a synthetic gray frame to confirm on-device that the
// GPU stack loads and runs. Watch logcat "AVF-Face" for the LiteRT init/backend
// lines; the returned string carries input size + cold/warm per-call latency so
// the Kotlin side can surface it. A synthetic gray frame has no face, so
// "face=no(gray)" is expected - this test validates load + run + decode timing,
// not detection quality. Static (jclass): no Editor instance needed.
JNI_FN(jstring, nativeFaceDetectSmokeTest)(JNIEnv* env, jclass /*clazz*/,
                                           jbyteArray jbytes) {
    auto report = [&](const std::string& msg) {
        LOGI("face smoke: %s", msg.c_str());
        return env->NewStringUTF(msg.c_str());
    };
    if (!jbytes) return report("FAIL: no model bytes");
    const jsize n = env->GetArrayLength(jbytes);
    if (n <= 0) return report("FAIL: empty model");
    std::vector<uint8_t> bytes(static_cast<size_t>(n));
    env->GetByteArrayRegion(jbytes, 0, n, reinterpret_cast<jbyte*>(bytes.data()));

    auto det = avf::android::FaceLandmarkDetector::create(bytes.data(), bytes.size());
    if (!det) return report("FAIL: detector create failed (see AVF-Face log)");

    const int side = det->input_size();
    if (side <= 0) return report("FAIL: bad input size");
    std::vector<float> gray(static_cast<size_t>(side) * side * 3, 0.5f);

    constexpr int kRuns = 20;
    double cold_ms = 0.0;
    double warm_min_ms = 1e9;
    double warm_sum_ms = 0.0;
    int warm_n = 0;
    size_t last_count = 0;
    bool got_face = false;
    for (int i = 0; i < kRuns; ++i) {
        const auto t0 = std::chrono::steady_clock::now();
        auto res = det->detect(gray.data(), side, side);
        const auto t1 = std::chrono::steady_clock::now();
        const double ms =
            std::chrono::duration<double, std::milli>(t1 - t0).count();
        if (i == 0) {
            cold_ms = ms;
        } else {
            warm_min_ms = std::min(warm_min_ms, ms);
            warm_sum_ms += ms;
            ++warm_n;
        }
        if (res) {
            got_face = true;
            last_count = res->size();
        }
    }
    const double warm_avg_ms = warm_n > 0 ? warm_sum_ms / warm_n : 0.0;

    char buf[320];
    std::snprintf(buf, sizeof(buf),
                  "OK input=%dx%d cold=%.2fms warm_avg=%.2fms warm_min=%.2fms "
                  "face=%s landmarks=%zu",
                  side, side, cold_ms, warm_avg_ms, warm_min_ms,
                  got_face ? "yes" : "no(gray)", last_count);
    return report(buf);
}

// Real-image variant of the bring-up smoke test (ADR-0049): runs the detector on
// a pre-cropped, normalized RGB face image (`rgb` = side*side*3 floats in [0,1],
// row-major NHWC) supplied by the Kotlin side (a face crop of a real photo). It
// proves decode end-to-end: a positive face-presence gate plus 468 landmarks
// whose (x,y) fall inside the [0,1] ROI frame. Returns a summary with the
// landmark count, bounding box, and a couple of sample points.
JNI_FN(jstring, nativeFaceDetectOnRgb)(JNIEnv* env, jclass /*clazz*/,
                                       jbyteArray jmodel, jfloatArray jrgb,
                                       jint jside) {
    auto report = [&](const std::string& msg) {
        LOGI("face real: %s", msg.c_str());
        return env->NewStringUTF(msg.c_str());
    };
    if (!jmodel || !jrgb) return report("FAIL: null args");
    const jsize mn = env->GetArrayLength(jmodel);
    const jsize rn = env->GetArrayLength(jrgb);
    const int side = jside;
    if (mn <= 0 || side <= 0 || rn != side * side * 3) {
        return report("FAIL: bad sizes");
    }

    std::vector<uint8_t> model(static_cast<size_t>(mn));
    env->GetByteArrayRegion(jmodel, 0, mn, reinterpret_cast<jbyte*>(model.data()));
    std::vector<float> rgb(static_cast<size_t>(rn));
    env->GetFloatArrayRegion(jrgb, 0, rn, rgb.data());

    auto det = avf::android::FaceLandmarkDetector::create(model.data(), model.size());
    if (!det) return report("FAIL: detector create failed");
    if (det->input_size() != side) return report("FAIL: input size mismatch");

    const auto t0 = std::chrono::steady_clock::now();
    auto res = det->detect(rgb.data(), side, side);
    const auto t1 = std::chrono::steady_clock::now();
    const double ms =
        std::chrono::duration<double, std::milli>(t1 - t0).count();

    if (!res) {
        char buf[128];
        std::snprintf(buf, sizeof(buf),
                      "ran OK but no face / low presence (detect=%.2fms)", ms);
        return report(buf);
    }

    float minx = 1e9f, miny = 1e9f, maxx = -1e9f, maxy = -1e9f;
    for (const auto& lm : *res) {
        minx = std::min(minx, lm.x);
        maxx = std::max(maxx, lm.x);
        miny = std::min(miny, lm.y);
        maxy = std::max(maxy, lm.y);
    }
    const auto& p0 = (*res)[0];
    char buf[320];
    std::snprintf(buf, sizeof(buf),
                  "FACE landmarks=%zu x[%.3f,%.3f] y[%.3f,%.3f] "
                  "p0=(%.3f,%.3f,%.3f) detect=%.2fms",
                  res->size(), minx, maxx, miny, maxy, p0.x, p0.y, p0.z, ms);
    return report(buf);
}

// GPU texture-in bring-up (ADR-0049): uploads the pre-cropped face RGB once into
// a GL_TEXTURE_2D (in the detector's shared context), then loops the texture->
// SSBO compute preprocess + on-GPU inference, so we measure the true zero-CPU-
// upload steady-state path and confirm it decodes the same landmarks as the CPU
// path. `rgb` = side*side*3 floats in [0,1], NHWC. Must run on a thread whose
// current context shares with the detector's (the create() call makes it so).
JNI_FN(jstring, nativeFaceDetectViaTexture)(JNIEnv* env, jclass /*clazz*/,
                                            jbyteArray jmodel, jfloatArray jrgb,
                                            jint jside) {
    auto report = [&](const std::string& msg) {
        LOGI("face tex: %s", msg.c_str());
        return env->NewStringUTF(msg.c_str());
    };
    if (!jmodel || !jrgb) return report("FAIL: null args");
    const jsize mn = env->GetArrayLength(jmodel);
    const jsize rn = env->GetArrayLength(jrgb);
    const int side = jside;
    if (mn <= 0 || side <= 0 || rn != side * side * 3) {
        return report("FAIL: bad sizes");
    }

    std::vector<uint8_t> model(static_cast<size_t>(mn));
    env->GetByteArrayRegion(jmodel, 0, mn, reinterpret_cast<jbyte*>(model.data()));
    std::vector<float> rgb(static_cast<size_t>(rn));
    env->GetFloatArrayRegion(jrgb, 0, rn, rgb.data());

    auto det = avf::android::FaceLandmarkDetector::create(model.data(), model.size());
    if (!det) return report("FAIL: detector create failed");
    if (det->input_size() != side) return report("FAIL: input size mismatch");

    // Upload the RGB once into a side x side float texture (NEAREST: we sample
    // exact texel centers, so no float-linear extension is needed).
    GLuint tex = 0;
    glGenTextures(1, &tex);
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGB32F, side, side, 0, GL_RGB, GL_FLOAT,
                 rgb.data());
    glBindTexture(GL_TEXTURE_2D, 0);
    if (glGetError() != GL_NO_ERROR) {
        glDeleteTextures(1, &tex);
        return report("FAIL: texture upload");
    }

    constexpr int kRuns = 20;
    double cold_ms = 0.0, warm_min_ms = 1e9, warm_sum_ms = 0.0;
    int warm_n = 0;
    std::optional<avf::LandmarkSet> last;
    for (int i = 0; i < kRuns; ++i) {
        const auto t0 = std::chrono::steady_clock::now();
        auto res = det->detect_texture(tex, side, side);
        const auto t1 = std::chrono::steady_clock::now();
        const double ms =
            std::chrono::duration<double, std::milli>(t1 - t0).count();
        if (i == 0) {
            cold_ms = ms;
        } else {
            warm_min_ms = std::min(warm_min_ms, ms);
            warm_sum_ms += ms;
            ++warm_n;
        }
        if (res) last = std::move(res);
    }
    glDeleteTextures(1, &tex);

    if (!last) return report("ran OK but no face / low presence");
    float minx = 1e9f, miny = 1e9f, maxx = -1e9f, maxy = -1e9f;
    for (const auto& lm : *last) {
        minx = std::min(minx, lm.x);
        maxx = std::max(maxx, lm.x);
        miny = std::min(miny, lm.y);
        maxy = std::max(maxy, lm.y);
    }
    const double warm_avg_ms = warm_n > 0 ? warm_sum_ms / warm_n : 0.0;
    char buf[320];
    std::snprintf(buf, sizeof(buf),
                  "FACE landmarks=%zu x[%.3f,%.3f] y[%.3f,%.3f] "
                  "cold=%.2fms warm_avg=%.2fms warm_min=%.2fms",
                  last->size(), minx, maxx, miny, maxy, cold_ms, warm_avg_ms,
                  warm_min_ms);
    return report(buf);
}

}  // extern "C"
