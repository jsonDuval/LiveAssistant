// VieNeu-TTS v3 Nano (ONNX, CPU) cho Android — 4 graph + vong lap Euler + sea-g2p phonemizer.
// ORT va sea-g2p duoc dlopen luc chay (sherpa-onnx da dong goi libonnxruntime.so trong APK).
#include <jni.h>
#include <dlfcn.h>
#include <android/log.h>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <random>
#include <string>
#include <vector>
#include "onnxruntime_c_api.h"

#define TAG "LiveAsst"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// ---- sea-g2p C ABI (sea_g2p.h), lay qua dlsym ----
struct sea_g2p;
typedef sea_g2p *(*p_open)(const char *);
typedef char *(*p_phon)(const sea_g2p *, const char *, int);
typedef void (*p_strfree)(char *);
typedef const char *(*p_err)(void);

static const OrtApi *g_ort = nullptr;
static OrtEnv *g_env = nullptr;
static OrtSession *g_text = nullptr, *g_dur = nullptr, *g_ve = nullptr, *g_dec = nullptr;
static std::string g_text_out, g_dur_out, g_ve_out, g_dec_out;
static OrtValue *g_null_ctx = nullptr, *g_null_spk = nullptr, *g_null_style = nullptr, *g_null_mask = nullptr;
static sea_g2p *g_g2p = nullptr;
static p_phon g_phonemize = nullptr;
static p_phon g_normalize = nullptr;
static p_strfree g_free = nullptr;

static const float SR = 24000.f;
static const int LATENT_C = 144;

static std::string fail(OrtStatus *st) {
    std::string m = (st && g_ort->GetErrorMessage(st)) ? g_ort->GetErrorMessage(st) : "ort error";
    if (st) g_ort->ReleaseStatus(st);
    LOGE("ort: %s", m.c_str());
    return m;
}

static size_t countOf(const int64_t *shape, size_t n) {
    size_t c = 1;
    for (size_t i = 0; i < n; i++) c *= (size_t) shape[i];
    return c;
}

static OrtValue *tensor(void *data, const int64_t *shape, size_t ndim, ONNXTensorElementDataType t) {
    OrtMemoryInfo *mi = nullptr;
    g_ort->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &mi);
    size_t esz = (t == ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64) ? 8 : (t == ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL ? 1 : 4);
    OrtValue *v = nullptr;
    g_ort->CreateTensorWithDataAsOrtValue(mi, data, countOf(shape, ndim) * esz, shape, ndim, t, &v);
    g_ort->ReleaseMemoryInfo(mi);
    return v;
}

static std::string outputName(OrtSession *s) {
    OrtAllocator *alloc = nullptr;
    g_ort->GetAllocatorWithDefaultOptions(&alloc);
    char *name = nullptr;
    g_ort->SessionGetOutputName(s, 0, alloc, &name);
    std::string out = name ? name : "";
    g_ort->AllocatorFree(alloc, name);
    return out;
}

// Chay 1 session (chi 1 output) -> OrtValue* (caller ReleaseValue); out_count = so phan tu.
static OrtValue *run(OrtSession *s, const std::string &out_name, const char *const *in_names,
                     const OrtValue *const *ins, size_t n_in, size_t *out_count, std::string *err) {
    const char *on = out_name.c_str();
    OrtValue *out = nullptr;
    OrtStatus *st = g_ort->Run(s, nullptr, in_names, ins, n_in, &on, 1, &out);
    if (st) { *err = fail(st); return nullptr; }
    if (out_count) {
        OrtTensorTypeAndShapeInfo *info = nullptr;
        g_ort->GetTensorTypeAndShape(out, &info);
        g_ort->GetTensorShapeElementCount(info, out_count);
        g_ort->ReleaseTensorTypeAndShapeInfo(info);
    }
    return out;
}

static OrtSession *loadSession(const std::string &path, OrtSessionOptions *so, std::string *err) {
    OrtSession *s = nullptr;
    OrtStatus *st = g_ort->CreateSession(g_env, path.c_str(), so, &s);
    if (st) { *err = fail(st); return nullptr; }
    return s;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_liveassistant_app_VieneuNano_nativeInit(JNIEnv *env, jclass, jstring jdir, jstring jdict, jint threads,
                                                   jlong bos, jlong eos, jfloatArray jnullSpk,
                                                   jfloatArray jnullStyle) {
    if (g_text) return env->NewStringUTF("");
    const char *dir = env->GetStringUTFChars(jdir, nullptr);
    const char *dict = env->GetStringUTFChars(jdict, nullptr);
    std::string d = dir;
    std::string err;

    void *h = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_GLOBAL);
    if (!h) err = std::string("dlopen onnxruntime: ") + (dlerror() ? dlerror() : "?");
    if (err.empty()) {
        // OrtGetApiBase la HAM tra ve con tro struct (khong phai bien)
        auto getBase = (const OrtApiBase *(*)()) dlsym(h, "OrtGetApiBase");
        const OrtApiBase *base = getBase ? getBase() : nullptr;
        if (!base) err = "khong co OrtGetApiBase";
        else {
            g_ort = base->GetApi(ORT_API_VERSION);
            LOGE("ortapi=%p ver=%s", (const void *) g_ort, base->GetVersionString ? base->GetVersionString() : "?");
            if (!g_ort) err = "GetApi null";
            else if (g_ort->CreateEnv(ORT_LOGGING_LEVEL_ERROR, "vieneu", &g_env)) err = "CreateEnv fail";
        }
    }
    OrtSessionOptions *so = nullptr;
    if (err.empty()) {
        g_ort->CreateSessionOptions(&so);
        g_ort->SetIntraOpNumThreads(so, threads);
        g_ort->SetInterOpNumThreads(so, 1);
        g_ort->SetSessionGraphOptimizationLevel(so, ORT_ENABLE_ALL);
        g_ort->SetSessionLogSeverityLevel(so, 3);
        g_text = loadSession(d + "/text_encoder.onnx", so, &err);
        if (err.empty()) g_dur = loadSession(d + "/duration_predictor.onnx", so, &err);
        if (err.empty()) g_ve = loadSession(d + "/vector_estimator.onnx", so, &err);
        if (err.empty()) g_dec = loadSession(d + "/codec_decoder.onnx", so, &err);
        if (err.empty()) {
            g_text_out = outputName(g_text);
            g_dur_out = outputName(g_dur);
            g_ve_out = outputName(g_ve);
            g_dec_out = outputName(g_dec);
        }
    }
    // null context (voice-independent) + null spk/style cho nhanh unconditional cua CFG — tinh 1 lan
    if (err.empty()) {
        // buffer phai song lau hon tensor -> static
        static std::vector<float> nspk, nstyle;
        static int64_t nids[2];
        static uint8_t nmask[2] = {1, 1};
        nspk.resize(env->GetArrayLength(jnullSpk));
        nstyle.resize(env->GetArrayLength(jnullStyle));
        env->GetFloatArrayRegion(jnullSpk, 0, (jsize) nspk.size(), nspk.data());
        env->GetFloatArrayRegion(jnullStyle, 0, (jsize) nstyle.size(), nstyle.data());
        nids[0] = bos;
        nids[1] = eos;
        int64_t ids_shape[2] = {1, 2};
        int64_t spk_shape[2] = {1, (int64_t) nspk.size()};
        int64_t style_shape[3] = {1, 50, 256};
        g_null_spk = tensor(nspk.data(), spk_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT);
        g_null_style = tensor(nstyle.data(), style_shape, 3, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT);
        g_null_mask = tensor(nmask, ids_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL);
        OrtValue *v_ids = tensor(nids, ids_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64);
        const char *names[2] = {"ids", "style"};
        const OrtValue *ins[2] = {v_ids, g_null_style};
        g_null_ctx = run(g_text, g_text_out, names, ins, 2, nullptr, &err);
        g_ort->ReleaseValue(v_ids);
    }
    if (err.empty()) {
        void *gh = dlopen("libsea_g2p_rs.so", RTLD_NOW);
        if (!gh) err = std::string("dlopen sea_g2p: ") + (dlerror() ? dlerror() : "?");
        else {
            auto open = (p_open) dlsym(gh, "sea_g2p_open");
            g_phonemize = (p_phon) dlsym(gh, "sea_g2p_phonemize");
            g_normalize = (p_phon) dlsym(gh, "sea_g2p_normalize");
            g_free = (p_strfree) dlsym(gh, "sea_g2p_string_free");
            auto lastErr = (p_err) dlsym(gh, "sea_g2p_last_error");
            if (!open || !g_phonemize || !g_free) err = "thieu symbol sea_g2p";
            else {
                g_g2p = open(dict);
                if (!g_g2p) err = std::string("sea_g2p_open: ") + (lastErr && lastErr() ? lastErr() : "?");
            }
        }
    }
    env->ReleaseStringUTFChars(jdir, dir);
    env->ReleaseStringUTFChars(jdict, dict);
    if (so) g_ort->ReleaseSessionOptions(so);
    if (!err.empty()) LOGE("vieneu init fail: %s", err.c_str());
    return env->NewStringUTF(err.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_liveassistant_app_VieneuNano_nativeNormalize(JNIEnv *env, jclass, jstring jtext) {
    const char *t = env->GetStringUTFChars(jtext, nullptr);
    char *n = g_normalize(g_g2p, t, 1);
    env->ReleaseStringUTFChars(jtext, t);
    if (!n) return nullptr;
    jstring out = env->NewStringUTF(n);
    g_free(n);
    return out;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_liveassistant_app_VieneuNano_nativePhonemize(JNIEnv *env, jclass, jstring jtext) {
    const char *t = env->GetStringUTFChars(jtext, nullptr);
    char *ph = g_phonemize(g_g2p, t, 1);
    env->ReleaseStringUTFChars(jtext, t);
    if (!ph) return nullptr;
    jstring out = env->NewStringUTF(ph);
    g_free(ph);
    return out;
}

// trim im lang 2 dau (giu 40ms) + fade cosine 15ms — y het vieneu_utils.core_utils.trim_and_fade
static std::vector<float> trimAndFade(std::vector<float> &w) {
    if (w.empty()) return w;
    const int win = (int) (0.01f * SR);
    int nwin = (int) w.size() / win;
    if (nwin == 0) return w;
    float thresh = std::pow(10.f, -45.f / 20.f);
    int first = -1, last = -1;
    for (int i = 0; i < nwin; i++) {
        float m = 0;
        for (int j = 0; j < win; j++) m += std::fabs(w[i * win + j]);
        if (m / win > thresh) { if (first < 0) first = i; last = i; }
    }
    if (first < 0) return w;
    int keep = (int) (0.04f * SR);
    int a = std::max(0, first * win - keep);
    int b = (int) w.size() - std::max(0, ((int) w.size() - (last + 1) * win) - keep);
    std::vector<float> out(w.begin() + a, w.begin() + b);
    int n = std::min((int) (0.015f * SR), (int) out.size() / 2);
    for (int i = 0; i < n; i++) {
        float r = 0.5f - 0.5f * std::cos((float) M_PI * i / (n > 1 ? n - 1 : 1));
        out[i] *= r;
        out[out.size() - 1 - i] *= r;
    }
    return out;
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_liveassistant_app_VieneuNano_nativeSynth(JNIEnv *env, jclass, jlongArray jids, jfloatArray jspk,
                                                   jfloatArray jstyle, jint steps, jfloat cfg, jfloat sway,
                                                   jfloat speed, jfloat fps) {
    if (!g_text) return nullptr;
    jsize L = env->GetArrayLength(jids);
    std::vector<int64_t> ids(L);
    env->GetLongArrayRegion(jids, 0, L, ids.data());
    std::vector<float> spk(env->GetArrayLength(jspk)), style(env->GetArrayLength(jstyle));
    env->GetFloatArrayRegion(jspk, 0, (jsize) spk.size(), spk.data());
    env->GetFloatArrayRegion(jstyle, 0, (jsize) style.size(), style.data());
    std::vector<uint8_t> mask((size_t) L, 1);

    std::string err;
    int64_t ids_shape[2] = {1, L};
    int64_t mask_shape[2] = {1, L};
    int64_t spk_shape[2] = {1, (int64_t) spk.size()};
    int64_t style_shape[3] = {1, 50, 256};
    OrtValue *v_ids = tensor(ids.data(), ids_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64);
    OrtValue *v_mask = tensor(mask.data(), mask_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL);
    OrtValue *v_spk = tensor(spk.data(), spk_shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT);
    OrtValue *v_style = tensor(style.data(), style_shape, 3, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT);

    const char *n2[2] = {"ids", "style"};
    const OrtValue *in2[2] = {v_ids, v_style};
    OrtValue *ctx = run(g_text, g_text_out, n2, in2, 2, nullptr, &err);
    if (ctx) {
        const char *n3[3] = {"ctx", "ctx_mask", "spk"};
        const OrtValue *in3[3] = {ctx, v_mask, v_spk};
        OrtValue *o = run(g_dur, g_dur_out, n3, in3, 3, nullptr, &err);
        if (o) {
            float *p = nullptr;
            g_ort->GetTensorMutableData(o, (void **) &p);
            double secs = std::exp((double) p[0]) / std::max((double) speed, 1e-3);
            if (secs > 15.0) secs = 15.0;
            int T = (int) std::lround(secs * fps);
            if (T < 2) T = 2;
            g_ort->ReleaseValue(o);

            std::vector<float> x((size_t) LATENT_C * T);
            std::mt19937 rng(std::random_device{}());
            std::normal_distribution<float> nd(0.f, 1.f);
            for (auto &v : x) v = nd(rng);

            int n = steps > 0 ? steps : 1;
            std::vector<double> tg(n + 1);
            for (int i = 0; i <= n; i++) {
                double u = (double) i / n;
                tg[i] = u + (double) sway * (std::cos(M_PI / 2 * u) - 1 + u);
            }
            int64_t x_shape[3] = {1, LATENT_C, T};
            int64_t t_shape[1] = {1};
            const char *names[6] = {"x", "t", "ctx", "ctx_mask", "spk", "style"};
            for (int i = 0; i < n && err.empty(); i++) {
                float t = (float) tg[i];
                OrtValue *v_x = tensor(x.data(), x_shape, 3, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT);
                OrtValue *v_t = tensor(&t, t_shape, 1, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT);
                const OrtValue *ins[6] = {v_x, v_t, ctx, v_mask, v_spk, v_style};
                size_t cnt = 0;
                OrtValue *vo = run(g_ve, g_ve_out, names, ins, 6, &cnt, &err);
                if (vo) {
                    float *v = nullptr;
                    g_ort->GetTensorMutableData(vo, (void **) &v);
                    if (cfg > 0 && g_null_ctx) {
                        const OrtValue *insu[6] = {v_x, v_t, g_null_ctx, g_null_mask, g_null_spk, g_null_style};
                        OrtValue *vuo = run(g_ve, g_ve_out, names, insu, 6, &cnt, &err);
                        if (vuo) {
                            float *vu = nullptr;
                            g_ort->GetTensorMutableData(vuo, (void **) &vu);
                            for (size_t k = 0; k < cnt; k++) v[k] = vu[k] + (float) cfg * (v[k] - vu[k]);
                            g_ort->ReleaseValue(vuo);
                        }
                    }
                    float dt = (float) (tg[i + 1] - tg[i]);
                    for (size_t k = 0; k < x.size() && k < cnt; k++) x[k] += dt * v[k];
                    g_ort->ReleaseValue(vo);
                }
                g_ort->ReleaseValue(v_x);
                g_ort->ReleaseValue(v_t);
            }
            if (err.empty()) {
                OrtValue *v_x2 = tensor(x.data(), x_shape, 3, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT);
                const char *dn[1] = {"x"};
                const OrtValue *din[1] = {v_x2};
                size_t n_out = 0;
                OrtValue *wav = run(g_dec, g_dec_out, dn, din, 1, &n_out, &err);
                g_ort->ReleaseValue(v_x2);
                if (wav) {
                    float *wp = nullptr;
                    g_ort->GetTensorMutableData(wav, (void **) &wp);
                    std::vector<float> w(wp, wp + n_out);
                    g_ort->ReleaseValue(wav);
                    for (auto &v : w) v = std::fmin(1.f, std::fmax(-1.f, v));
                    w = trimAndFade(w);
                    jfloatArray res = env->NewFloatArray((jsize) w.size());
                    env->SetFloatArrayRegion(res, 0, (jsize) w.size(), w.data());
                    g_ort->ReleaseValue(v_ids); g_ort->ReleaseValue(v_mask);
                    g_ort->ReleaseValue(v_spk); g_ort->ReleaseValue(v_style);
                    g_ort->ReleaseValue(ctx);
                    return res;
                }
            }
        }
    }
    if (ctx) g_ort->ReleaseValue(ctx);
    g_ort->ReleaseValue(v_ids); g_ort->ReleaseValue(v_mask);
    g_ort->ReleaseValue(v_spk); g_ort->ReleaseValue(v_style);
    LOGE("vieneu synth fail: %s", err.c_str());
    return nullptr;
}
