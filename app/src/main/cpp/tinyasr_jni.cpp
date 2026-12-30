#include <jni.h>
#include <time.h>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>
#include "tinyasr.h"
#include "tinylid.h"

static tinyasr_models* g_models[2] = {nullptr, nullptr}; // 0: zh, 1: en
static tinyasr_session* g_session = nullptr;
static tinyasr_file* g_file = nullptr;
static TinylidModel* g_lid = nullptr;

static const char* LANG_CANDIDATES = "zh-Hans,en";

static double monotonic_clock() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<double>(ts.tv_sec) + static_cast<double>(ts.tv_nsec) / 1e9;
}

static std::vector<uint8_t> read_file(const char* path) {
    std::vector<uint8_t> data;
    FILE* f = fopen(path, "rb");
    if (!f) return data;
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return data; }
    long n = ftell(f);
    if (n <= 0) { fclose(f); return data; }
    rewind(f);
    data.resize(static_cast<size_t>(n));
    size_t got = fread(data.data(), 1, data.size(), f);
    fclose(f);
    if (got != data.size()) data.clear();
    return data;
}

static void free_all() {
    if (g_file) { tinyasr_file_free(g_file); g_file = nullptr; }
    if (g_session) { tinyasr_session_free(g_session); g_session = nullptr; }
    if (g_lid) { tinylid_free(g_lid); g_lid = nullptr; }
    for (int i = 0; i < 2; i++) {
        if (g_models[i]) { tinyasr_free(g_models[i]); g_models[i] = nullptr; }
    }
}

static const char* cstr(JNIEnv* env, jstring s) {
    return s ? env->GetStringUTFChars(s, nullptr) : nullptr;
}
static void release(JNIEnv* env, jstring s, const char* p) {
    if (p && s) env->ReleaseStringUTFChars(s, p);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_voicenote_offline_TinyAsrEngine_nativeLoadMulti(
        JNIEnv* env, jclass, jstring zh_path, jstring en_path,
        jstring vad_path, jstring para_path, jstring lid_path) {
    free_all();
    char err[512] = {0};

    const char* zh = cstr(env, zh_path);
    const char* en = cstr(env, en_path);
    const char* vad = cstr(env, vad_path);
    const char* para = cstr(env, para_path);
    const char* lid = cstr(env, lid_path);

    const char* paths[2] = {zh, en};
    const char* names[2] = {"zh.tzf", "en-es-it-pt.tzf"};
    for (int i = 0; i < 2; i++) {
        err[0] = 0;
        g_models[i] = tinyasr_load_file(paths[i], vad, err, sizeof(err));
        if (!g_models[i]) {
            std::string msg = std::string("加载 ") + names[i] + " 失败：" + (err[0] ? err : "unknown");
            release(env, zh_path, zh); release(env, en_path, en);
            release(env, vad_path, vad); release(env, para_path, para); release(env, lid_path, lid);
            free_all();
            return env->NewStringUTF(msg.c_str());
        }
        if (para) {
            err[0] = 0;
            if (tinyasr_set_para_file(g_models[i], para, err, sizeof(err)) != 1) {
                std::string msg = std::string("加载段落模型失败：") + (err[0] ? err : "unknown");
                release(env, zh_path, zh); release(env, en_path, en);
                release(env, vad_path, vad); release(env, para_path, para); release(env, lid_path, lid);
                free_all();
                return env->NewStringUTF(msg.c_str());
            }
        }
        tinyasr_set_threads(g_models[i], 2);
    }

    std::vector<uint8_t> lid_bytes = read_file(lid);
    if (lid_bytes.empty()) {
        release(env, zh_path, zh); release(env, en_path, en);
        release(env, vad_path, vad); release(env, para_path, para); release(env, lid_path, lid);
        free_all();
        return env->NewStringUTF("读取 tinylid.bin 失败");
    }
    g_lid = tinylid_load(lid_bytes.data(), lid_bytes.size());
    if (!g_lid) {
        release(env, zh_path, zh); release(env, en_path, en);
        release(env, vad_path, vad); release(env, para_path, para); release(env, lid_path, lid);
        free_all();
        return env->NewStringUTF("加载语言检测模型失败");
    }
    std::vector<uint8_t> vad_bytes = read_file(vad);
    if (!vad_bytes.empty()) tinylid_set_vad(g_lid, vad_bytes.data(), vad_bytes.size());
    tinylid_set_threads(g_lid, 2);

    release(env, zh_path, zh); release(env, en_path, en);
    release(env, vad_path, vad); release(env, para_path, para); release(env, lid_path, lid);
    return nullptr;
}

/* Returns detected language code ("zh-Hans" / "en"), or nullptr. */
extern "C" JNIEXPORT jstring JNICALL
Java_com_voicenote_offline_TinyAsrEngine_nativeDetectLang(
        JNIEnv* env, jclass, jfloatArray pcm) {
    if (!g_lid || !pcm) return nullptr;
    jsize n = env->GetArrayLength(pcm);
    if (n <= 0) return nullptr;
    jfloat* buf = env->GetFloatArrayElements(pcm, nullptr);
    char lang[32] = {0};
    float prob = 0.f;
    int32_t r = tinylid_detect(g_lid, buf, static_cast<size_t>(n),
                               LANG_CANDIDATES, lang, sizeof(lang), &prob);
    env->ReleaseFloatArrayElements(pcm, buf, JNI_ABORT);
    if (r != 1 || lang[0] == 0) return nullptr;
    /* 若上游残留粤语/繁体代码，统一归入普通话模型 */
    if (strncmp(lang, "yue", 3) == 0 || strncmp(lang, "zh-HK", 5) == 0) {
        return env->NewStringUTF("zh-Hans");
    }
    return env->NewStringUTF(lang);
}

static tinyasr_models* model_for_lang(const char* lang) {
    if (!lang) return g_models[0];
    if (strncmp(lang, "en", 2) == 0) return g_models[1];
    return g_models[0];
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_voicenote_offline_TinyAsrEngine_nativeStart(
        JNIEnv* env, jclass, jstring lang) {
    if (g_session) { tinyasr_session_free(g_session); g_session = nullptr; }
    const char* l = cstr(env, lang);
    tinyasr_models* m = model_for_lang(l);
    if (!m) {
        release(env, lang, l);
        return env->NewStringUTF("model not loaded");
    }
    char err[512] = {0};
    g_session = tinyasr_session_new(m, l, monotonic_clock, 4, 0, err, sizeof(err));
    release(env, lang, l);
    if (!g_session) return env->NewStringUTF(err[0] ? err : "tinyasr_session_new failed");
    return nullptr;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_voicenote_offline_TinyAsrEngine_nativePush(
        JNIEnv* env, jclass, jfloatArray pcm) {
    if (!g_session) return nullptr;
    jsize n = env->GetArrayLength(pcm);
    if (n <= 0) return nullptr;
    jfloat* buf = env->GetFloatArrayElements(pcm, nullptr);
    const char* json = tinyasr_session_push(g_session, buf, static_cast<size_t>(n));
    jstring result = json ? env->NewStringUTF(json) : nullptr;
    env->ReleaseFloatArrayElements(pcm, buf, JNI_ABORT);
    return result;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_voicenote_offline_TinyAsrEngine_nativeFinish(JNIEnv* env, jclass) {
    if (!g_session) return nullptr;
    const char* json = tinyasr_session_finish(g_session);
    jstring result = json ? env->NewStringUTF(json) : nullptr;
    tinyasr_session_free(g_session);
    g_session = nullptr;
    return result;
}

/* ===== 导入音频：文件识别（full-context，按语言自动选模型） ===== */

extern "C" JNIEXPORT jstring JNICALL
Java_com_voicenote_offline_TinyAsrEngine_nativeFileStart(
        JNIEnv* env, jclass, jstring lang) {
    if (g_file) { tinyasr_file_free(g_file); g_file = nullptr; }
    const char* l = cstr(env, lang);
    tinyasr_models* m = model_for_lang(l);
    if (!m) {
        release(env, lang, l);
        return env->NewStringUTF("model not loaded");
    }
    char err[512] = {0};
    g_file = tinyasr_file_new(m, l, 4, err, sizeof(err));
    release(env, lang, l);
    if (!g_file) return env->NewStringUTF(err[0] ? err : "tinyasr_file_new failed");
    return nullptr;
}

/* Drain every ready piece from tinyasr_file_next and flatten the per-piece JSON
   arrays into ONE flat array of word objects: [{"text",...},{"text",...}].
   Concatenating the piece arrays directly would produce [[...],[...]] and Java's
   renderWords (which expects objects) would silently drop every word in it. */
static jstring drain_pieces(JNIEnv* env) {
    std::string all = "[";
    bool first = true;
    const char* json;
    while ((json = tinyasr_file_next(g_file)) != nullptr) {
        const char* p = json;
        while (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r') ++p;
        if (*p != '[') continue;
        ++p;
        size_t len = strlen(p);
        while (len > 0) {
            char c = p[len - 1];
            if (c == ']' || c == ' ' || c == '\t' || c == '\n' || c == '\r') --len;
            else break;
        }
        if (len == 0) continue;
        if (!first) all += ',';
        all.append(p, len);
        first = false;
    }
    all += ']';
    return env->NewStringUTF(all.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_voicenote_offline_TinyAsrEngine_nativeFilePush(
        JNIEnv* env, jclass, jfloatArray pcm) {
    if (!g_file) return nullptr;
    jsize n = env->GetArrayLength(pcm);
    if (n <= 0) return nullptr;
    jfloat* buf = env->GetFloatArrayElements(pcm, nullptr);
    tinyasr_file_push(g_file, buf, static_cast<size_t>(n));
    env->ReleaseFloatArrayElements(pcm, buf, JNI_ABORT);
    return drain_pieces(env);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_voicenote_offline_TinyAsrEngine_nativeFileFinish(JNIEnv* env, jclass) {
    if (!g_file) return nullptr;
    tinyasr_file_finish(g_file);
    jstring result = drain_pieces(env);
    tinyasr_file_free(g_file);
    g_file = nullptr;
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_voicenote_offline_TinyAsrEngine_nativeFileCancel(JNIEnv*, jclass) {
    if (g_file) { tinyasr_file_free(g_file); g_file = nullptr; }
}

extern "C" JNIEXPORT void JNICALL
Java_com_voicenote_offline_TinyAsrEngine_nativeRelease(JNIEnv*, jclass) {
    free_all();
}
