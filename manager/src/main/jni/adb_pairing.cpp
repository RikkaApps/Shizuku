#include <jni.h>
#include <dirent.h>
#include <cstring>
#include <cstdlib>
#include <cinttypes>
#include <climits>
#include <mutex>
#include <new>
#include <vector>
#include <sys/system_properties.h>
#include <openssl/curve25519.h>
#include <openssl/hkdf.h>
#include <openssl/evp.h>
#include <openssl/mem.h>
#include "adb_pairing.h"

#define LOG_TAG "AdbPairClient"

#include "logging.h"

// ---------------------------------------------------------

static constexpr spake2_role_t kClientRole = spake2_role_alice;
static constexpr spake2_role_t kServerRole = spake2_role_bob;

static const uint8_t kClientName[] = "adb pair client";
static const uint8_t kServerName[] = "adb pair server";

static constexpr size_t kHkdfKeyLength = 16;

struct PairingContextNative {
    std::mutex mtx;
    SPAKE2_CTX *spake2_ctx = nullptr;
    uint8_t key[SPAKE2_MAX_MSG_SIZE]{};
    size_t key_size = 0;

    EVP_AEAD_CTX *aes_ctx = nullptr;
    uint64_t dec_sequence = 0;
    uint64_t enc_sequence = 0;
};

static jlong PairingContext_Constructor(JNIEnv *env, jclass clazz, jboolean isClient, jbyteArray jPassword) {
    if (jPassword == nullptr) {
        return 0;
    }

    spake2_role_t spake_role;
    const uint8_t *my_name;
    const uint8_t *their_name;
    size_t my_len;
    size_t their_len;

    if (isClient) {
        spake_role = kClientRole;
        my_name = kClientName;
        my_len = sizeof(kClientName);
        their_name = kServerName;
        their_len = sizeof(kServerName);
    } else {
        spake_role = kServerRole;
        my_name = kServerName;
        my_len = sizeof(kServerName);
        their_name = kClientName;
        their_len = sizeof(kClientName);
    }

    auto spake2_ctx = SPAKE2_CTX_new(spake_role, my_name, my_len, their_name, their_len);
    if (spake2_ctx == nullptr) {
        LOGE("Unable to create a SPAKE2 context.");
        return 0;
    }

    auto pswd_size = env->GetArrayLength(jPassword);
    auto pswd = env->GetByteArrayElements(jPassword, nullptr);
    if (pswd == nullptr) {
        SPAKE2_CTX_free(spake2_ctx);
        return 0;
    }

    size_t key_size = 0;
    uint8_t key[SPAKE2_MAX_MSG_SIZE]{};
    int status = SPAKE2_generate_msg(spake2_ctx, key, &key_size, SPAKE2_MAX_MSG_SIZE,
                                     (uint8_t *) pswd, (size_t) pswd_size);
    env->ReleaseByteArrayElements(jPassword, pswd, JNI_ABORT);
    if (status != 1 || key_size == 0 || key_size > sizeof(key)) {
        LOGE("Unable to generate the SPAKE2 public key.");
        OPENSSL_cleanse(key, sizeof(key));
        SPAKE2_CTX_free(spake2_ctx);
        return 0;
    }

    auto ctx = new (std::nothrow) PairingContextNative();
    if (ctx == nullptr) {
        OPENSSL_cleanse(key, sizeof(key));
        SPAKE2_CTX_free(spake2_ctx);
        return 0;
    }
    ctx->spake2_ctx = spake2_ctx;
    memcpy(ctx->key, key, key_size);
    ctx->key_size = key_size;
    OPENSSL_cleanse(key, sizeof(key));
    return (jlong) ctx;
}

static jbyteArray PairingContext_Msg(JNIEnv *env, jobject obj, jlong ptr) {
    auto ctx = (PairingContextNative *) ptr;
    if (ctx == nullptr || ctx->key_size > INT32_MAX) {
        return nullptr;
    }
    jbyteArray our_msg = env->NewByteArray((jsize) ctx->key_size);
    if (our_msg == nullptr) {
        return nullptr;
    }
    env->SetByteArrayRegion(our_msg, 0, (jsize) ctx->key_size, (jbyte *) ctx->key);
    return our_msg;
}

static jboolean PairingContext_InitCipher(JNIEnv *env, jobject obj, jlong ptr, jbyteArray jTheirMsg) {
    auto ctx = (PairingContextNative *) ptr;
    if (ctx == nullptr || jTheirMsg == nullptr) {
        return JNI_FALSE;
    }

    std::lock_guard<std::mutex> lock(ctx->mtx);
    auto spake2_ctx = ctx->spake2_ctx;
    if (spake2_ctx == nullptr) {
        return JNI_FALSE;
    }
    auto their_msg_size = env->GetArrayLength(jTheirMsg);

    if (their_msg_size < 0 || their_msg_size > SPAKE2_MAX_MSG_SIZE) {
        LOGE("their_msg size [%d] invalid (max [%d]).", their_msg_size, SPAKE2_MAX_MSG_SIZE);
        return JNI_FALSE;
    }

    auto their_msg = env->GetByteArrayElements(jTheirMsg, nullptr);
    if (their_msg == nullptr) {
        return JNI_FALSE;
    }

    size_t key_material_len = 0;
    uint8_t key_material[SPAKE2_MAX_KEY_SIZE]{};
    int status = SPAKE2_process_msg(spake2_ctx, key_material, &key_material_len,
                                    sizeof(key_material), (uint8_t *) their_msg, (size_t) their_msg_size);

    env->ReleaseByteArrayElements(jTheirMsg, their_msg, JNI_ABORT);

    if (status != 1) {
        OPENSSL_cleanse(key_material, sizeof(key_material));
        LOGE("Unable to process their public key");
        return JNI_FALSE;
    }

    // --------
    uint8_t key[kHkdfKeyLength]{};
    uint8_t info[] = "adb pairing_auth aes-128-gcm key";

    status = HKDF(key, sizeof(key), EVP_sha256(), key_material, key_material_len, nullptr, 0, info,
                  sizeof(info) - 1);
    OPENSSL_cleanse(key_material, sizeof(key_material));
    if (status != 1) {
        OPENSSL_cleanse(key, sizeof(key));
        LOGE("HKDF");
        return JNI_FALSE;
    }

    EVP_AEAD_CTX *new_aes_ctx = EVP_AEAD_CTX_new(
            EVP_aead_aes_128_gcm(), key, sizeof(key), EVP_AEAD_DEFAULT_TAG_LENGTH);
    OPENSSL_cleanse(key, sizeof(key));

    if (!new_aes_ctx) {
        LOGE("EVP_AEAD_CTX_new");
        return JNI_FALSE;
    }

    if (ctx->aes_ctx) {
        EVP_AEAD_CTX_free(ctx->aes_ctx);
    }
    ctx->aes_ctx = new_aes_ctx;
    ctx->enc_sequence = 0;
    ctx->dec_sequence = 0;

    return JNI_TRUE;
}

static jbyteArray PairingContext_Encrypt(JNIEnv *env, jobject obj, jlong ptr, jbyteArray jIn) {
    auto ctx = (PairingContextNative *) ptr;
    if (ctx == nullptr || jIn == nullptr) {
        return nullptr;
    }

    std::lock_guard<std::mutex> lock(ctx->mtx);
    auto aes_ctx = ctx->aes_ctx;
    if (aes_ctx == nullptr || ctx->enc_sequence == UINT64_MAX) {
        return nullptr;
    }

    auto in_size = env->GetArrayLength(jIn);
    if (in_size < 0) {
        return nullptr;
    }
    auto in = env->GetByteArrayElements(jIn, nullptr);
    if (in == nullptr) {
        return nullptr;
    }

    size_t max_overhead = EVP_AEAD_max_overhead(EVP_AEAD_CTX_aead(aes_ctx));
    if ((size_t) in_size > SIZE_MAX - max_overhead) {
        env->ReleaseByteArrayElements(jIn, in, JNI_ABORT);
        return nullptr;
    }
    size_t out_size = (size_t) in_size + max_overhead;
    std::vector<uint8_t> out(out_size > 0 ? out_size : 1);

    size_t nonce_size = EVP_AEAD_nonce_length(EVP_AEAD_CTX_aead(aes_ctx));
    if (nonce_size < sizeof(ctx->enc_sequence) || nonce_size > EVP_AEAD_MAX_NONCE_LENGTH) {
        env->ReleaseByteArrayElements(jIn, in, JNI_ABORT);
        return nullptr;
    }
    uint8_t nonce[EVP_AEAD_MAX_NONCE_LENGTH]{};
    memcpy(nonce, &ctx->enc_sequence, sizeof(ctx->enc_sequence));

    size_t written_sz = 0;
    int status = EVP_AEAD_CTX_seal(aes_ctx, out.data(), &written_sz, out_size, nonce, nonce_size,
                                   (uint8_t *) in, (size_t) in_size, nullptr, 0);

    env->ReleaseByteArrayElements(jIn, in, JNI_ABORT);

    if (!status || written_sz > (size_t) INT32_MAX) {
        LOGE("Failed to encrypt (in_len=%d, out_len=%" PRIuPTR ")", in_size, out_size);
        return nullptr;
    }
    ++ctx->enc_sequence;

    jbyteArray jOut = env->NewByteArray((jsize) written_sz);
    if (jOut == nullptr) {
        return nullptr;
    }
    env->SetByteArrayRegion(jOut, 0, (jsize) written_sz, (jbyte *) out.data());
    return jOut;
}

static jbyteArray PairingContext_Decrypt(JNIEnv *env, jobject obj, jlong ptr, jbyteArray jIn) {
    auto ctx = (PairingContextNative *) ptr;
    if (ctx == nullptr || jIn == nullptr) {
        return nullptr;
    }

    std::lock_guard<std::mutex> lock(ctx->mtx);
    auto aes_ctx = ctx->aes_ctx;
    if (aes_ctx == nullptr || ctx->dec_sequence == UINT64_MAX) {
        return nullptr;
    }

    auto in_size = env->GetArrayLength(jIn);
    if (in_size < 0) {
        return nullptr;
    }
    auto in = env->GetByteArrayElements(jIn, nullptr);
    if (in == nullptr) {
        return nullptr;
    }

    size_t out_size = (size_t) in_size;
    std::vector<uint8_t> out(out_size > 0 ? out_size : 1);

    size_t nonce_size = EVP_AEAD_nonce_length(EVP_AEAD_CTX_aead(aes_ctx));
    if (nonce_size < sizeof(ctx->dec_sequence) || nonce_size > EVP_AEAD_MAX_NONCE_LENGTH) {
        env->ReleaseByteArrayElements(jIn, in, JNI_ABORT);
        return nullptr;
    }
    uint8_t nonce[EVP_AEAD_MAX_NONCE_LENGTH]{};
    memcpy(nonce, &ctx->dec_sequence, sizeof(ctx->dec_sequence));

    size_t written_sz = 0;
    int status = EVP_AEAD_CTX_open(aes_ctx, out.data(), &written_sz, out_size, nonce, nonce_size,
                                   (uint8_t *) in, (size_t) in_size, nullptr, 0);

    env->ReleaseByteArrayElements(jIn, in, JNI_ABORT);

    if (!status || written_sz > (size_t) INT32_MAX) {
        OPENSSL_cleanse(out.data(), out.size());
        LOGE("Failed to decrypt (in_len=%d, out_len=%" PRIuPTR ")", in_size, out_size);
        return nullptr;
    }
    ++ctx->dec_sequence;

    jbyteArray jOut = env->NewByteArray((jsize) written_sz);
    if (jOut != nullptr) {
        env->SetByteArrayRegion(jOut, 0, (jsize) written_sz, (jbyte *) out.data());
    }
    OPENSSL_cleanse(out.data(), out.size());
    return jOut;
}

static void PairingContext_Destroy(JNIEnv *env, jobject obj, jlong ptr) {
    auto ctx = (PairingContextNative *) ptr;
    if (ctx == nullptr) {
        return;
    }
    if (ctx->spake2_ctx) SPAKE2_CTX_free(ctx->spake2_ctx);
    if (ctx->aes_ctx) EVP_AEAD_CTX_free(ctx->aes_ctx);
    OPENSSL_cleanse(ctx->key, sizeof(ctx->key));
    delete ctx;
}

// ---------------------------------------------------------

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    JNIEnv *env = nullptr;

    if (vm->GetEnv((void **) &env, JNI_VERSION_1_6) != JNI_OK || env == nullptr)
        return -1;

    JNINativeMethod methods_PairingContext[] = {
            {"nativeConstructor", "(Z[B)J",  (void *) PairingContext_Constructor},
            {"nativeMsg",         "(J)[B",   (void *) PairingContext_Msg},
            {"nativeInitCipher",  "(J[B)Z",  (void *) PairingContext_InitCipher},
            {"nativeEncrypt",     "(J[B)[B", (void *) PairingContext_Encrypt},
            {"nativeDecrypt",     "(J[B)[B", (void *) PairingContext_Decrypt},
            {"nativeDestroy",     "(J)V",    (void *) PairingContext_Destroy},
    };

    jclass clazz = env->FindClass("moe/shizuku/manager/adb/PairingContext");
    if (clazz == nullptr) {
        return JNI_ERR;
    }
    if (env->RegisterNatives(clazz, methods_PairingContext,
                               sizeof(methods_PairingContext) / sizeof(JNINativeMethod)) < 0) {
        return JNI_ERR;
    }

    return JNI_VERSION_1_6;
}
