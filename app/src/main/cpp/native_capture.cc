// native_capture.cc - JNI bridge for the Capture path smoke test (ADR-0048,
// slice 1: live camera -> GL capture-render stage -> preview window).
//
// The JavaVM is registered in native_player.cc's JNI_OnLoad (single .so), so
// avf::android::set_jvm has already run by the time these entry points fire.

#include <jni.h>

#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <android/asset_manager.h>
#include <android/asset_manager_jni.h>
#include <camera/NdkCameraManager.h>
#include <camera/NdkCameraMetadata.h>

#include <algorithm>
#include <cstdio>
#include <memory>
#include <string>
#include <utility>
#include <vector>

#include "avf/core/element.h"    // State, StateChangeReturn
#include "avf/core/logger.h"
#include "avf/platforms/android/android_camera_src.h"
#include "avf/platforms/android/capture_render_stage.h"

namespace {

const char* const TAG = "native_capture";

// HAL_PIXEL_FORMAT_IMPLEMENTATION_DEFINED - the format a SurfaceTexture preview
// target negotiates with the camera. We pick sizes advertised for this format.
constexpr int32_t kFormatImplDefined = 0x22;

// Pick the largest camera output size (implementation-defined format) whose
// long edge does not exceed `max_long`. This is why the preview was blurry: we
// were writing a fixed 720p into a full-resolution SurfaceView. Returns {0,0}
// on any query failure (caller keeps its fallback size).
std::pair<int, int> pick_preview_size(const char* cam_id, int max_long) {
    ACameraManager* mgr = ACameraManager_create();
    if (!mgr) return {0, 0};
    ACameraMetadata* meta = nullptr;
    if (ACameraManager_getCameraCharacteristics(mgr, cam_id, &meta) != ACAMERA_OK) {
        ACameraManager_delete(mgr);
        return {0, 0};
    }
    int best_w = 0, best_h = 0;
    long best_area = 0;
    ACameraMetadata_const_entry e{};
    if (ACameraMetadata_getConstEntry(
            meta, ACAMERA_SCALER_AVAILABLE_STREAM_CONFIGURATIONS, &e) == ACAMERA_OK) {
        for (uint32_t i = 0; i + 3 < e.count; i += 4) {
            const int32_t fmt   = e.data.i32[i];
            const int32_t w     = e.data.i32[i + 1];
            const int32_t h     = e.data.i32[i + 2];
            const int32_t input = e.data.i32[i + 3];
            if (input) continue;                        // outputs only
            if (fmt != kFormatImplDefined) continue;
            if (std::max(w, h) > max_long) continue;
            const long area = static_cast<long>(w) * h;
            if (area > best_area) { best_area = area; best_w = w; best_h = h; }
        }
    }
    ACameraMetadata_free(meta);
    ACameraManager_delete(mgr);
    return {best_w, best_h};
}

// One live Capture session: the camera source, the render stage, and the
// preview ANativeWindow we acquired from the Java Surface.
struct CaptureSession {
    std::unique_ptr<avf::android::CaptureRenderStage> stage;
    std::unique_ptr<avf::android::AndroidCameraSrc>  camera;
    ANativeWindow*                                   preview_window = nullptr;
};

std::vector<uint8_t> load_asset(AAssetManager* assets, const char* path) {
    if (!assets) return {};
    AAsset* asset = AAssetManager_open(assets, path, AASSET_MODE_BUFFER);
    if (!asset) {
        AVF_ERROR(TAG, "asset not found: %s", path);
        return {};
    }
    const auto length = static_cast<size_t>(AAsset_getLength(asset));
    std::vector<uint8_t> bytes(length);
    const int read = AAsset_read(asset, bytes.data(), bytes.size());
    AAsset_close(asset);
    if (read != static_cast<int>(bytes.size())) {
        AVF_ERROR(TAG, "asset read failed: %s", path);
        return {};
    }
    return bytes;
}

}  // namespace

extern "C" {

#define JNI_FN(ret, name) \
    JNIEXPORT ret JNICALL \
    Java_com_example_audio_1video_1framework_1demo_NativeCapture_##name

JNI_FN(jlong, nativeStart)(JNIEnv* env, jobject, jobject surface,
                           jobject asset_manager, jint width, jint height,
                           jint camera_id) {
    if (!surface) { AVF_ERROR(TAG, "nativeStart: null surface"); return 0; }

    ANativeWindow* win = ANativeWindow_fromSurface(env, surface);
    if (!win) { AVF_ERROR(TAG, "ANativeWindow_fromSurface failed"); return 0; }

    // Match the capture resolution to the device instead of a fixed 720p: pick
    // the largest camera size whose long edge fits the preview window (capped at
    // 1920 so preview stays smooth). The GL offscreen FBO tracks this size, so
    // the preview is sharp rather than an upscaled 720p frame.
    int cap_w = width, cap_h = height;
    {
        const int screen_long = std::max(ANativeWindow_getWidth(win),
                                         ANativeWindow_getHeight(win));
        // Capture ABOVE the preview window and downsample to it: supersampling
        // gives a crisper, less-aliased preview than sampling near display size
        // (this is what "match the phone resolution" really needs, and is why the
        // stock camera looks sharper - it grabs a high-res sensor mode). Cap the
        // long edge at 4096 so we can reach the sensor's full-res modes.
        const int max_long = 4096;
        AVF_INFO(TAG, "preview window long edge=%d, capture cap=%d", screen_long, max_long);
        const auto best = pick_preview_size(std::to_string(camera_id).c_str(), max_long);
        if (best.first > 0 && best.second > 0) {
            cap_w = best.first;
            cap_h = best.second;
            AVF_INFO(TAG, "picked camera size %dx%d (screen long=%d, cap=%d)",
                     cap_w, cap_h, screen_long, max_long);
        } else {
            AVF_WARN(TAG, "camera size query failed; using fallback %dx%d", cap_w, cap_h);
        }
    }

    avf::android::CaptureRenderStage::Config cfg;
    cfg.camera_width  = cap_w;
    cfg.camera_height = cap_h;
    AAssetManager* assets = AAssetManager_fromJava(env, asset_manager);
    cfg.face_landmark_model = load_asset(assets, "models/face_landmark.tflite");
    // Face-detector bootstrap model (ADR-0051). Optional: if the asset is absent
    // the stage falls back to the legacy full-frame-landmark scan.
    cfg.face_detection_model =
        load_asset(assets, "models/face_detection_short_range.tflite");
    auto stage = avf::android::CaptureRenderStage::create(win, cfg);
    if (!stage) {
        AVF_ERROR(TAG, "CaptureRenderStage::create failed");
        ANativeWindow_release(win);
        return 0;
    }

    auto camera = std::make_unique<avf::android::AndroidCameraSrc>("capture.camera");
    avf::android::CameraConfig cc;
    cc.camera_id = std::to_string(camera_id);
    cc.width     = cap_w;
    cc.height    = cap_h;
    cc.framerate = 30;
    camera->set_config(cc);
    camera->set_target_surface(stage->camera_target_window());

    if (camera->change_state(avf::State::Playing) == avf::StateChangeReturn::Failure) {
        AVF_ERROR(TAG, "camera failed to reach PLAYING");
        camera->change_state(avf::State::Null);
        camera.reset();
        stage.reset();
        ANativeWindow_release(win);
        return 0;
    }

    auto* session = new CaptureSession{std::move(stage), std::move(camera), win};
    AVF_INFO(TAG, "capture started (%dx%d, camera %d) handle=%p", cap_w, cap_h,
             camera_id, (void*)session);
    return reinterpret_cast<jlong>(session);
}

JNI_FN(void, nativeSetEffect)(JNIEnv* env, jobject, jlong handle, jstring name) {
    auto* session = reinterpret_cast<CaptureSession*>(handle);
    if (!session || !session->stage) return;
    std::string effect;
    if (name) {
        const char* c = env->GetStringUTFChars(name, nullptr);
        if (c) { effect = c; env->ReleaseStringUTFChars(name, c); }
    }
    session->stage->set_effect(std::move(effect));
}

JNI_FN(void, nativeSetLandmarkOverlay)(JNIEnv*, jobject, jlong handle,
                                       jboolean enabled) {
    auto* session = reinterpret_cast<CaptureSession*>(handle);
    if (!session || !session->stage) return;
    session->stage->set_landmark_overlay(enabled == JNI_TRUE);
}

JNI_FN(void, nativeSetEffectIntensity)(JNIEnv*, jobject, jlong handle,
                                       jfloat strength) {
    auto* session = reinterpret_cast<CaptureSession*>(handle);
    if (!session || !session->stage) return;
    session->stage->set_effect_intensity(static_cast<float>(strength));
}

JNI_FN(jstring, nativeCaptureInfo)(JNIEnv* env, jobject, jlong handle) {
    auto* session = reinterpret_cast<CaptureSession*>(handle);
    if (!session || !session->stage) return env->NewStringUTF("");
    char buf[32];
    std::snprintf(buf, sizeof(buf), "%dx%d",
                  session->stage->camera_width(), session->stage->camera_height());
    return env->NewStringUTF(buf);
}

JNI_FN(void, nativeStop)(JNIEnv*, jobject, jlong handle) {
    auto* session = reinterpret_cast<CaptureSession*>(handle);
    if (!session) return;

    // Stop the camera first (stops the repeating request + closes the device),
    // then tear down the render stage (joins its thread + releases the
    // SurfaceTexture), then drop the preview window ref.
    if (session->camera) session->camera->change_state(avf::State::Null);
    session->camera.reset();
    session->stage.reset();
    if (session->preview_window) ANativeWindow_release(session->preview_window);
    delete session;
    AVF_INFO(TAG, "capture stopped handle=%p", (void*)session);
}

#undef JNI_FN

}  // extern "C"