#include <jni.h>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>
#include <algorithm>
#include <cctype>

#include "secret_obf.h"

namespace {

inline void secure_wipe(void* ptr, size_t len) {
    volatile uint8_t* p = reinterpret_cast<volatile uint8_t*>(ptr);
    while (len--) {
        *p++ = 0;
    }
}

inline uint32_t rotr(uint32_t x, uint32_t n) {
    return (x >> n) | (x << (32 - n));
}

void sha256_raw(const uint8_t* data, size_t len, uint8_t out[32]) {
    static const uint32_t k[64] = {
        0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u,
        0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
        0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u,
        0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
        0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu,
        0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
        0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u,
        0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
        0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u,
        0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
        0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u,
        0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
        0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u,
        0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
        0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u,
        0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u
    };

    uint32_t h[8] = {
        0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
        0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u
    };

    const uint64_t bit_len = static_cast<uint64_t>(len) * 8ULL;
    size_t padded_len = ((len + 9 + 63) / 64) * 64;
    std::vector<uint8_t> buf(padded_len, 0);
    if (len > 0) {
        std::memcpy(buf.data(), data, len);
    }
    buf[len] = 0x80u;
    for (int i = 0; i < 8; ++i) {
        buf[padded_len - 1 - i] = static_cast<uint8_t>((bit_len >> (i * 8)) & 0xFFu);
    }

    uint32_t w[64];
    for (size_t offset = 0; offset < padded_len; offset += 64) {
        const uint8_t* chunk = buf.data() + offset;
        for (int i = 0; i < 16; ++i) {
            w[i] = (static_cast<uint32_t>(chunk[i * 4]) << 24) |
                   (static_cast<uint32_t>(chunk[i * 4 + 1]) << 16) |
                   (static_cast<uint32_t>(chunk[i * 4 + 2]) << 8) |
                   (static_cast<uint32_t>(chunk[i * 4 + 3]));
        }
        for (int i = 16; i < 64; ++i) {
            uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }

        uint32_t a = h[0], b = h[1], c = h[2], d = h[3];
        uint32_t e = h[4], f = h[5], g = h[6], hh = h[7];

        for (int i = 0; i < 64; ++i) {
            uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
            uint32_t ch = (e & f) ^ ((~e) & g);
            uint32_t temp1 = hh + S1 + ch + k[i] + w[i];
            uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t temp2 = S0 + maj;

            hh = g;
            g = f;
            f = e;
            e = d + temp1;
            d = c;
            c = b;
            b = a;
            a = temp1 + temp2;
        }

        h[0] += a; h[1] += b; h[2] += c; h[3] += d;
        h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
    }

    for (int i = 0; i < 8; ++i) {
        out[i * 4] = static_cast<uint8_t>((h[i] >> 24) & 0xFFu);
        out[i * 4 + 1] = static_cast<uint8_t>((h[i] >> 16) & 0xFFu);
        out[i * 4 + 2] = static_cast<uint8_t>((h[i] >> 8) & 0xFFu);
        out[i * 4 + 3] = static_cast<uint8_t>(h[i] & 0xFFu);
    }

    secure_wipe(w, sizeof(w));
    secure_wipe(buf.data(), buf.size());
}

std::string to_hex_lower(const uint8_t* data, size_t len) {
    static const char hex_chars[] = "0123456789abcdef";
    std::string out;
    out.resize(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out[i * 2] = hex_chars[(data[i] >> 4) & 0x0Fu];
        out[i * 2 + 1] = hex_chars[data[i] & 0x0Fu];
    }
    return out;
}

void hmac_sha256_raw(
    const uint8_t* key, size_t key_len,
    const uint8_t* msg, size_t msg_len,
    uint8_t out[32]
) {
    uint8_t key_block[64];
    std::memset(key_block, 0, sizeof(key_block));
    if (key_len > 64) {
        sha256_raw(key, key_len, key_block);
    } else if (key_len > 0) {
        std::memcpy(key_block, key, key_len);
    }

    std::vector<uint8_t> inner_buf(64 + msg_len);
    for (size_t i = 0; i < 64; ++i) {
        inner_buf[i] = key_block[i] ^ 0x36u;
    }
    if (msg_len > 0) {
        std::memcpy(inner_buf.data() + 64, msg, msg_len);
    }
    uint8_t inner_hash[32];
    sha256_raw(inner_buf.data(), inner_buf.size(), inner_hash);

    uint8_t outer_buf[64 + 32];
    for (size_t i = 0; i < 64; ++i) {
        outer_buf[i] = key_block[i] ^ 0x5Cu;
    }
    std::memcpy(outer_buf + 64, inner_hash, 32);
    sha256_raw(outer_buf, sizeof(outer_buf), out);

    secure_wipe(key_block, sizeof(key_block));
    secure_wipe(inner_hash, sizeof(inner_hash));
    secure_wipe(outer_buf, sizeof(outer_buf));
    secure_wipe(inner_buf.data(), inner_buf.size());
}

bool clear_jni_exception(JNIEnv* env) {
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return true;
    }
    return false;
}

bool constant_time_eq(const uint8_t* a, const uint8_t* b, size_t len) {
    uint8_t diff = 0;
    for (size_t i = 0; i < len; ++i) {
        diff |= (a[i] ^ b[i]);
    }
    return diff == 0;
}

std::string decode_expected_package() {
    std::string pkg;
    pkg.resize(xiaoou_sec::kPkgLen);
    for (size_t i = 0; i < xiaoou_sec::kPkgLen; ++i) {
        uint8_t salt = static_cast<uint8_t>((i * 0x3Du + 0x5Au) & 0xFFu);
        uint8_t e = xiaoou_sec::kPkgEnc[i];
        uint8_t m = xiaoou_sec::kPkgMask[i];
        pkg[i] = static_cast<char>(e ^ m ^ salt);
    }
    return pkg;
}

bool verify_caller_identity(JNIEnv* env, jobject context) {
    if (context == nullptr) return false;

    jclass ctx_cls = env->GetObjectClass(context);
    if (ctx_cls == nullptr || clear_jni_exception(env)) return false;

    // 1. Check package name == "com.car.xiaoouscreen"
    jmethodID mid_get_pkg = env->GetMethodID(ctx_cls, "getPackageName", "()Ljava/lang/String;");
    if (mid_get_pkg == nullptr || clear_jni_exception(env)) {
        env->DeleteLocalRef(ctx_cls);
        return false;
    }
    jstring j_pkg = static_cast<jstring>(env->CallObjectMethod(context, mid_get_pkg));
    if (j_pkg == nullptr || clear_jni_exception(env)) {
        env->DeleteLocalRef(ctx_cls);
        return false;
    }
    const char* pkg_chars = env->GetStringUTFChars(j_pkg, nullptr);
    std::string expected_pkg = decode_expected_package();
    bool pkg_ok = (pkg_chars != nullptr && expected_pkg == pkg_chars);
    if (pkg_chars != nullptr) env->ReleaseStringUTFChars(j_pkg, pkg_chars);
    secure_wipe(&expected_pkg[0], expected_pkg.size());
    if (!pkg_ok) {
        env->DeleteLocalRef(j_pkg);
        env->DeleteLocalRef(ctx_cls);
        return false;
    }

    // If expected cert check is disabled (e.g., missing cert config), fail closed
    if (!xiaoou_sec::kCertCheckEnabled) {
        env->DeleteLocalRef(j_pkg);
        env->DeleteLocalRef(ctx_cls);
        return false;
    }

    // 2. Get PackageManager
    jmethodID mid_get_pm = env->GetMethodID(ctx_cls, "getPackageManager", "()Landroid/content/pm/PackageManager;");
    if (mid_get_pm == nullptr || clear_jni_exception(env)) {
        env->DeleteLocalRef(j_pkg);
        env->DeleteLocalRef(ctx_cls);
        return false;
    }
    jobject pm = env->CallObjectMethod(context, mid_get_pm);
    env->DeleteLocalRef(ctx_cls);
    if (pm == nullptr || clear_jni_exception(env)) {
        env->DeleteLocalRef(j_pkg);
        return false;
    }

    // 3. Check Build.VERSION.SDK_INT
    jint sdk_int = 28;
    jclass ver_cls = env->FindClass("android/os/Build$VERSION");
    if (ver_cls != nullptr && !clear_jni_exception(env)) {
        jfieldID fid_sdk = env->GetStaticFieldID(ver_cls, "SDK_INT", "I");
        if (fid_sdk != nullptr && !clear_jni_exception(env)) {
            sdk_int = env->GetStaticIntField(ver_cls, fid_sdk);
        }
        env->DeleteLocalRef(ver_cls);
    } else {
        clear_jni_exception(env);
    }

    jclass pm_cls = env->GetObjectClass(pm);
    jmethodID mid_get_pkg_info = env->GetMethodID(
        pm_cls, "getPackageInfo", "(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;"
    );
    env->DeleteLocalRef(pm_cls);
    if (mid_get_pkg_info == nullptr || clear_jni_exception(env)) {
        env->DeleteLocalRef(pm);
        env->DeleteLocalRef(j_pkg);
        return false;
    }

    const jint flags = (sdk_int >= 28) ? 0x08000000 : 64;
    jobject pkg_info = env->CallObjectMethod(pm, mid_get_pkg_info, j_pkg, flags);
    env->DeleteLocalRef(pm);
    env->DeleteLocalRef(j_pkg);
    if (pkg_info == nullptr || clear_jni_exception(env)) {
        return false;
    }

    jobjectArray sig_array = nullptr;
    jclass pkg_info_cls = env->GetObjectClass(pkg_info);

    if (sdk_int >= 28) {
        jfieldID fid_signing_info = env->GetFieldID(
            pkg_info_cls, "signingInfo", "Landroid/content/pm/SigningInfo;"
        );
        if (fid_signing_info != nullptr && !clear_jni_exception(env)) {
            jobject signing_info = env->GetObjectField(pkg_info, fid_signing_info);
            if (signing_info != nullptr && !clear_jni_exception(env)) {
                jclass si_cls = env->GetObjectClass(signing_info);
                jmethodID mid_apk_signers = env->GetMethodID(
                    si_cls, "getApkContentsSigners", "()[Landroid/content/pm/Signature;"
                );
                if (mid_apk_signers != nullptr && !clear_jni_exception(env)) {
                    sig_array = static_cast<jobjectArray>(env->CallObjectMethod(signing_info, mid_apk_signers));
                }
                env->DeleteLocalRef(si_cls);
                env->DeleteLocalRef(signing_info);
            }
        }
    } else {
        jfieldID fid_sigs = env->GetFieldID(
            pkg_info_cls, "signatures", "[Landroid/content/pm/Signature;"
        );
        if (fid_sigs != nullptr && !clear_jni_exception(env)) {
            sig_array = static_cast<jobjectArray>(env->GetObjectField(pkg_info, fid_sigs));
        }
    }

    env->DeleteLocalRef(pkg_info_cls);
    env->DeleteLocalRef(pkg_info);

    if (sig_array == nullptr || clear_jni_exception(env)) {
        return false;
    }

    jsize sig_count = env->GetArrayLength(sig_array);
    if (sig_count <= 0) {
        env->DeleteLocalRef(sig_array);
        return false;
    }

    uint8_t expected_cert[32];
    for (size_t i = 0; i < 32; ++i) {
        uint8_t salt = static_cast<uint8_t>((i * 0x1Fu + 0x73u) & 0xFFu);
        expected_cert[i] = xiaoou_sec::kCertSha256Enc[i] ^ xiaoou_sec::kCertSha256Mask[i] ^ salt;
    }

    bool matched = false;
    jclass sig_cls = env->FindClass("android/content/pm/Signature");
    jmethodID mid_to_bytes = (sig_cls != nullptr)
        ? env->GetMethodID(sig_cls, "toByteArray", "()[B")
        : nullptr;

    if (mid_to_bytes != nullptr && !clear_jni_exception(env)) {
        for (jsize i = 0; i < sig_count; ++i) {
            jobject sig_obj = env->GetObjectArrayElement(sig_array, i);
            if (sig_obj == nullptr || clear_jni_exception(env)) continue;

            jbyteArray cert_bytes = static_cast<jbyteArray>(env->CallObjectMethod(sig_obj, mid_to_bytes));
            env->DeleteLocalRef(sig_obj);
            if (cert_bytes == nullptr || clear_jni_exception(env)) continue;

            jsize cert_len = env->GetArrayLength(cert_bytes);
            jbyte* raw_ptr = env->GetByteArrayElements(cert_bytes, nullptr);
            if (raw_ptr != nullptr && cert_len > 0) {
                uint8_t actual_sha256[32];
                sha256_raw(reinterpret_cast<const uint8_t*>(raw_ptr), static_cast<size_t>(cert_len), actual_sha256);
                if (constant_time_eq(actual_sha256, expected_cert, 32)) {
                    matched = true;
                }
                secure_wipe(actual_sha256, sizeof(actual_sha256));
            }
            if (raw_ptr != nullptr) {
                env->ReleaseByteArrayElements(cert_bytes, raw_ptr, JNI_ABORT);
            }
            env->DeleteLocalRef(cert_bytes);
            if (matched) break;
        }
    }

    secure_wipe(expected_cert, sizeof(expected_cert));
    if (sig_cls != nullptr) env->DeleteLocalRef(sig_cls);
    env->DeleteLocalRef(sig_array);
    clear_jni_exception(env);
    return matched;
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_car_xiaoouscreen_security_XiaoOuHmacSigner_nativeSignPayload(
    JNIEnv* env,
    jobject /* thiz */,
    jobject context,
    jstring method,
    jstring pathWithQuery,
    jstring timestamp,
    jbyteArray body
) {
    if (xiaoou_sec::kSecretLen == 0) {
        return env->NewStringUTF("");
    }
    if (!verify_caller_identity(env, context)) {
        return env->NewStringUTF("");
    }
    if (method == nullptr || pathWithQuery == nullptr || timestamp == nullptr) {
        return env->NewStringUTF("");
    }

    const char* method_c = env->GetStringUTFChars(method, nullptr);
    const char* path_c = env->GetStringUTFChars(pathWithQuery, nullptr);
    const char* ts_c = env->GetStringUTFChars(timestamp, nullptr);

    if (method_c == nullptr || path_c == nullptr || ts_c == nullptr) {
        if (method_c) env->ReleaseStringUTFChars(method, method_c);
        if (path_c) env->ReleaseStringUTFChars(pathWithQuery, path_c);
        if (ts_c) env->ReleaseStringUTFChars(timestamp, ts_c);
        return env->NewStringUTF("");
    }

    std::string method_upper(method_c);
    for (char& ch : method_upper) {
        ch = static_cast<char>(std::toupper(static_cast<unsigned char>(ch)));
    }

    // 1. bodyHash = SHA256_hex(body)
    uint8_t body_digest[32];
    if (body != nullptr) {
        jsize body_len = env->GetArrayLength(body);
        if (body_len > 0) {
            jbyte* body_ptr = env->GetByteArrayElements(body, nullptr);
            if (body_ptr != nullptr) {
                sha256_raw(reinterpret_cast<const uint8_t*>(body_ptr), static_cast<size_t>(body_len), body_digest);
                env->ReleaseByteArrayElements(body, body_ptr, JNI_ABORT);
            } else {
                sha256_raw(nullptr, 0, body_digest);
            }
        } else {
            sha256_raw(nullptr, 0, body_digest);
        }
    } else {
        sha256_raw(nullptr, 0, body_digest);
    }
    std::string body_hex = to_hex_lower(body_digest, 32);

    // 2. payload = METHOD + "\n" + pathWithQuery + "\n" + timestamp + "\n" + bodyHash
    std::string payload;
    payload.reserve(method_upper.size() + std::strlen(path_c) + std::strlen(ts_c) + body_hex.size() + 4);
    payload.append(method_upper);
    payload.push_back('\n');
    payload.append(path_c);
    payload.push_back('\n');
    payload.append(ts_c);
    payload.push_back('\n');
    payload.append(body_hex);

    env->ReleaseStringUTFChars(method, method_c);
    env->ReleaseStringUTFChars(pathWithQuery, path_c);
    env->ReleaseStringUTFChars(timestamp, ts_c);

    // 3. Reconstruct XOR-obfuscated HMAC secret on stack, compute HMAC, then wipe
    std::vector<uint8_t> secret(xiaoou_sec::kSecretLen);
    for (size_t i = 0; i < xiaoou_sec::kSecretLen; ++i) {
        uint8_t salt = static_cast<uint8_t>((i * 0x5Au + 0xA5u) & 0xFFu);
        uint8_t e = xiaoou_sec::kSecretEnc[i];
        uint8_t m = xiaoou_sec::kSecretMask[i];
        secret[i] = e ^ m ^ salt;
    }

    uint8_t sig_raw[32];
    hmac_sha256_raw(
        secret.data(),
        secret.size(),
        reinterpret_cast<const uint8_t*>(payload.data()),
        payload.size(),
        sig_raw
    );
    secure_wipe(secret.data(), secret.size());
    secure_wipe(&payload[0], payload.size());

    std::string sig_hex = to_hex_lower(sig_raw, 32);
    secure_wipe(sig_raw, sizeof(sig_raw));

    return env->NewStringUTF(sig_hex.c_str());
}
