// JNI bridge: Kotlin <-> engine. Native threads call back into Kotlin through TransferEngine.onNativeEvent.
#include <jni.h>

#include <memory>
#include <string>
#include <vector>

#include "secure.h"
#include "share64/engine.h"

namespace {

JavaVM* g_vm = nullptr;

struct ThreadEnv {
  JNIEnv* env = nullptr;
  bool attached = false;
  ~ThreadEnv() {
    if (attached && g_vm) g_vm->DetachCurrentThread();
  }
};
thread_local ThreadEnv t_env;

JNIEnv* current_env() {
  if (t_env.env) return t_env.env;
  JNIEnv* env = nullptr;
  const jint r = g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
  if (r == JNI_OK) {
    t_env.env = env;
    return env;
  }
  if (r == JNI_EDETACHED) {
    JavaVMAttachArgs args;
    args.version = JNI_VERSION_1_6;
    args.name = const_cast<char*>("share64-native");
    args.group = nullptr;
    if (g_vm->AttachCurrentThread(&env, &args) == JNI_OK) {
      t_env.env = env;
      t_env.attached = true;
      return env;
    }
  }
  return nullptr;
}

// JNI strings are *modified* UTF-8 (CESU-8 for emoji). Always go through UTF-16 so names like
// "photo 😀.jpg" survive both ways.
std::string to_utf8(JNIEnv* env, jstring js) {
  std::string out;
  if (!js) return out;
  const jsize n = env->GetStringLength(js);
  const jchar* c = env->GetStringChars(js, nullptr);
  if (!c) return out;
  for (jsize i = 0; i < n; ++i) {
    uint32_t cp = c[i];
    if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < n && c[i + 1] >= 0xDC00 && c[i + 1] <= 0xDFFF) {
      cp = 0x10000 + ((cp - 0xD800) << 10) + (c[i + 1] - 0xDC00);
      ++i;
    } else if (cp >= 0xD800 && cp <= 0xDFFF) {
      cp = 0xFFFD;
    }
    if (cp < 0x80) {
      out.push_back(static_cast<char>(cp));
    } else if (cp < 0x800) {
      out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
      out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp < 0x10000) {
      out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
      out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
      out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else {
      out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
      out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
      out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
      out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    }
  }
  env->ReleaseStringChars(js, c);
  return out;
}

jstring from_utf8(JNIEnv* env, const std::string& s) {
  if (s.empty()) return env->NewString(nullptr, 0);
  std::u16string u;
  u.reserve(s.size());
  const unsigned char* p = reinterpret_cast<const unsigned char*>(s.data());
  const size_t n = s.size();
  for (size_t i = 0; i < n;) {
    uint32_t cp = 0xFFFD;
    size_t len = 1;
    const unsigned char b = p[i];
    if (b < 0x80) {
      cp = b;
    } else if ((b & 0xE0) == 0xC0 && i + 1 < n && (p[i + 1] & 0xC0) == 0x80) {
      cp = ((b & 0x1F) << 6) | (p[i + 1] & 0x3F);
      len = 2;
      if (cp < 0x80) cp = 0xFFFD;
    } else if ((b & 0xF0) == 0xE0 && i + 2 < n && (p[i + 1] & 0xC0) == 0x80 && (p[i + 2] & 0xC0) == 0x80) {
      cp = ((b & 0x0F) << 12) | ((p[i + 1] & 0x3F) << 6) | (p[i + 2] & 0x3F);
      len = 3;
      if (cp < 0x800 || (cp >= 0xD800 && cp <= 0xDFFF)) cp = 0xFFFD;
    } else if ((b & 0xF8) == 0xF0 && i + 3 < n && (p[i + 1] & 0xC0) == 0x80 && (p[i + 2] & 0xC0) == 0x80 &&
               (p[i + 3] & 0xC0) == 0x80) {
      cp = ((b & 0x07) << 18) | ((p[i + 1] & 0x3F) << 12) | ((p[i + 2] & 0x3F) << 6) | (p[i + 3] & 0x3F);
      len = 4;
      if (cp < 0x10000 || cp > 0x10FFFF) cp = 0xFFFD;
    }
    i += len;
    if (cp >= 0x10000) {
      cp -= 0x10000;
      u.push_back(static_cast<char16_t>(0xD800 + (cp >> 10)));
      u.push_back(static_cast<char16_t>(0xDC00 + (cp & 0x3FF)));
    } else {
      u.push_back(static_cast<char16_t>(cp));
    }
  }
  return env->NewString(reinterpret_cast<const jchar*>(u.data()), static_cast<jsize>(u.size()));
}

class JniSink : public s64::EventSink {
 public:
  JniSink(JNIEnv* env, jobject owner) {
    owner_ = env->NewGlobalRef(owner);
    jclass cls = env->GetObjectClass(owner);
    method_ = env->GetMethodID(cls, "onNativeEvent",
                               "(IJIIIJJJJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;ZLjava/lang/String;)V");
    env->DeleteLocalRef(cls);
  }
  void release(JNIEnv* env) {
    if (owner_) env->DeleteGlobalRef(owner_);
    owner_ = nullptr;
  }

  void on_event(const s64::Event& e) override {
    JNIEnv* env = current_env();
    if (!env || !owner_ || !method_) return;
    jstring jname = e.name.empty() ? nullptr : from_utf8(env, e.name);
    jstring jmsg = e.message.empty() ? nullptr : from_utf8(env, e.message);
    jstring jpeer = e.peer_id.empty() ? nullptr : from_utf8(env, e.peer_id);
    jstring jgroup = e.group.empty() ? nullptr : from_utf8(env, e.group);
    env->CallVoidMethod(owner_, method_, static_cast<jint>(e.kind), static_cast<jlong>(e.transfer_id),
                        static_cast<jint>(e.dir), static_cast<jint>(e.err), static_cast<jint>(e.attempt),
                        static_cast<jlong>(e.total), static_cast<jlong>(e.done),
                        static_cast<jlong>(e.verified), static_cast<jlong>(e.bps), jname, jmsg, jpeer,
                        static_cast<jboolean>(e.trusted ? JNI_TRUE : JNI_FALSE), jgroup);
    if (env->ExceptionCheck()) env->ExceptionClear();  // a listener bug must never kill a worker thread
    if (jname) env->DeleteLocalRef(jname);
    if (jmsg) env->DeleteLocalRef(jmsg);
    if (jpeer) env->DeleteLocalRef(jpeer);
    if (jgroup) env->DeleteLocalRef(jgroup);
  }

 private:
  jobject owner_ = nullptr;
  jmethodID method_ = nullptr;
};

struct Handle {
  std::unique_ptr<JniSink> sink;
  std::unique_ptr<s64::Engine> engine;
};

Handle* H(jlong h) { return reinterpret_cast<Handle*>(h); }

// id 0 = a single file (the strings may then be null).
s64::GroupInfo make_group(JNIEnv* env, jlong id, jint files, jlong bytes, jstring name, jstring rel_dir) {
  s64::GroupInfo g;
  if (id == 0) return g;
  g.id = static_cast<uint64_t>(id);
  g.files = files > 0 ? static_cast<uint32_t>(files) : 0;
  g.bytes = bytes > 0 ? static_cast<uint64_t>(bytes) : 0;
  g.name = name ? to_utf8(env, name) : std::string();
  g.rel_dir = rel_dir ? to_utf8(env, rel_dir) : std::string();
  return g;
}

std::string to_bytes(JNIEnv* env, jbyteArray a) {
  std::string out;
  if (!a) return out;
  const jsize n = env->GetArrayLength(a);
  out.resize(static_cast<size_t>(n));
  if (n > 0) env->GetByteArrayRegion(a, 0, n, reinterpret_cast<jbyte*>(&out[0]));
  return out;
}

jbyteArray from_bytes(JNIEnv* env, const uint8_t* d, size_t n) {
  jbyteArray a = env->NewByteArray(static_cast<jsize>(n));
  if (a && n > 0) env->SetByteArrayRegion(a, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte*>(d));
  return a;
}

// [error code, peer id, device name] as strings: one return type for every outcome.
jobjectArray probe_result(JNIEnv* env, s64::Err e, const s64::PeerAuth& p) {
  jclass str = env->FindClass("java/lang/String");
  jobjectArray arr = env->NewObjectArray(3, str, nullptr);
  env->DeleteLocalRef(str);
  if (!arr) return nullptr;
  jstring code = env->NewStringUTF(std::to_string(static_cast<int>(e)).c_str());
  env->SetObjectArrayElement(arr, 0, code);
  env->DeleteLocalRef(code);
  if (e == s64::Err::Ok) {
    jstring id = from_utf8(env, p.id_hex);
    jstring name = from_utf8(env, p.device);
    env->SetObjectArrayElement(arr, 1, id);
    env->SetObjectArrayElement(arr, 2, name);
    env->DeleteLocalRef(id);
    env->DeleteLocalRef(name);
  }
  return arr;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
  g_vm = vm;
  return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL Java_com_share64_core_TransferEngine_nativeCreate(
    JNIEnv* env, jobject self, jstring device, jint chunk, jint slots, jint workers, jboolean auto_accept,
    jboolean auto_accept_trusted, jbyteArray identity) {
  try {
    auto h = std::make_unique<Handle>();
    h->sink = std::make_unique<JniSink>(env, self);
    s64::Config cfg;
    cfg.device_name = to_utf8(env, device);
    if (chunk > 0) cfg.chunk_size = static_cast<uint32_t>(chunk);
    if (slots > 0) cfg.slots = static_cast<uint32_t>(slots);
    if (workers > 0) cfg.workers = static_cast<uint32_t>(workers);
    cfg.auto_accept = auto_accept == JNI_TRUE;
    cfg.auto_accept_trusted = auto_accept_trusted == JNI_TRUE;
    cfg.identity_private = to_bytes(env, identity);
    h->engine = std::make_unique<s64::Engine>(cfg, h->sink.get());
    return reinterpret_cast<jlong>(h.release());
  } catch (...) {
    return 0;
  }
}

JNIEXPORT void JNICALL Java_com_share64_core_TransferEngine_nativeDestroy(JNIEnv* env, jobject, jlong handle) {
  std::unique_ptr<Handle> h(H(handle));
  if (!h) return;
  h->engine.reset();  // cancels + joins every worker thread before the sink goes away
  if (h->sink) h->sink->release(env);
}

// Returns the bound port (>0) or the negative s64::Err code.
JNIEXPORT jint JNICALL Java_com_share64_core_TransferEngine_nativeStartReceiver(
    JNIEnv* env, jobject, jlong handle, jstring dir, jint port) {
  Handle* h = H(handle);
  if (!h) return -static_cast<jint>(s64::Err::Internal);
  uint16_t bound = 0;
  const s64::Err e = h->engine->start_receiver(to_utf8(env, dir), static_cast<uint16_t>(port), &bound);
  return e == s64::Err::Ok ? static_cast<jint>(bound) : -static_cast<jint>(e);
}

JNIEXPORT void JNICALL Java_com_share64_core_TransferEngine_nativeStopReceiver(JNIEnv*, jobject, jlong handle) {
  if (Handle* h = H(handle)) h->engine->stop_receiver();
}

JNIEXPORT jlong JNICALL Java_com_share64_core_TransferEngine_nativeSendFile(
    JNIEnv* env, jobject, jlong handle, jstring host, jint port, jstring path, jstring name, jstring peer,
    jlong group_id, jint group_files, jlong group_bytes, jstring group_name, jstring rel_dir) {
  Handle* h = H(handle);
  if (!h) return 0;
  return static_cast<jlong>(h->engine->send_file(to_utf8(env, host), static_cast<uint16_t>(port),
                                                 to_utf8(env, path), to_utf8(env, name), to_utf8(env, peer),
                                                 make_group(env, group_id, group_files, group_bytes, group_name, rel_dir)));
}

JNIEXPORT jlong JNICALL Java_com_share64_core_TransferEngine_nativeSendFd(
    JNIEnv* env, jobject, jlong handle, jstring host, jint port, jint fd, jstring name, jstring peer,
    jlong group_id, jint group_files, jlong group_bytes, jstring group_name, jstring rel_dir) {
  Handle* h = H(handle);
  if (!h) return 0;
  return static_cast<jlong>(h->engine->send_fd(to_utf8(env, host), static_cast<uint16_t>(port), fd,
                                               to_utf8(env, name), to_utf8(env, peer),
                                               make_group(env, group_id, group_files, group_bytes, group_name, rel_dir)));
}

JNIEXPORT void JNICALL Java_com_share64_core_TransferEngine_nativeRespond(JNIEnv*, jobject, jlong handle,
                                                                          jlong id, jboolean accept) {
  if (Handle* h = H(handle)) h->engine->respond(static_cast<uint64_t>(id), accept == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_com_share64_core_TransferEngine_nativeCancel(JNIEnv*, jobject, jlong handle, jlong id) {
  if (Handle* h = H(handle)) h->engine->cancel(static_cast<uint64_t>(id));
}

JNIEXPORT void JNICALL Java_com_share64_core_TransferEngine_nativeNetworkChanged(
    JNIEnv*, jobject, jlong handle, jboolean up, jboolean drop_connections) {
  if (Handle* h = H(handle)) h->engine->network_changed(up == JNI_TRUE, drop_connections == JNI_TRUE);
}

JNIEXPORT jint JNICALL Java_com_share64_core_TransferEngine_nativeUpdatePeer(
    JNIEnv* env, jobject, jlong handle, jstring peer, jstring host, jint port) {
  Handle* h = H(handle);
  if (!h) return 0;
  return static_cast<jint>(h->engine->update_peer_address(to_utf8(env, peer), to_utf8(env, host),
                                                          static_cast<uint16_t>(port)));
}

JNIEXPORT jstring JNICALL Java_com_share64_core_TransferEngine_nativeDeviceId(JNIEnv* env, jobject, jlong handle) {
  Handle* h = H(handle);
  return h ? from_utf8(env, h->engine->device_id()) : nullptr;
}

JNIEXPORT void JNICALL Java_com_share64_core_TransferEngine_nativeSetTrusted(JNIEnv* env, jobject, jlong handle,
                                                                             jobjectArray ids) {
  Handle* h = H(handle);
  if (!h) return;
  std::vector<std::string> list;
  const jsize n = ids ? env->GetArrayLength(ids) : 0;
  for (jsize i = 0; i < n; ++i) {
    jstring s = static_cast<jstring>(env->GetObjectArrayElement(ids, i));
    list.push_back(to_utf8(env, s));
    env->DeleteLocalRef(s);
  }
  h->engine->set_trusted(list);
}

JNIEXPORT void JNICALL Java_com_share64_core_TransferEngine_nativeSetBlocked(JNIEnv* env, jobject, jlong handle,
                                                                             jobjectArray ids) {
  Handle* h = H(handle);
  if (!h) return;
  std::vector<std::string> list;
  const jsize n = ids ? env->GetArrayLength(ids) : 0;
  for (jsize i = 0; i < n; ++i) {
    jstring s = static_cast<jstring>(env->GetObjectArrayElement(ids, i));
    list.push_back(to_utf8(env, s));
    env->DeleteLocalRef(s);
  }
  h->engine->set_blocked(list);
}

JNIEXPORT void JNICALL Java_com_share64_core_TransferEngine_nativeSetPairingSecret(JNIEnv* env, jobject,
                                                                                   jlong handle, jbyteArray secret) {
  if (Handle* h = H(handle)) h->engine->set_pairing_secret(to_bytes(env, secret));
}

// ---------------------------------------------------------------------------------------------
// Identity and peer checks that need no running engine (used by the device list and QR scanning).
// ---------------------------------------------------------------------------------------------

JNIEXPORT jbyteArray JNICALL Java_com_share64_core_NativeCrypto_generatePrivateKey(JNIEnv* env, jobject) {
  uint8_t k[s64::kKeyLen];
  if (!s64::crypto::random_bytes(k, sizeof k)) return nullptr;
  jbyteArray a = from_bytes(env, k, sizeof k);
  crypto_wipe(k, sizeof k);
  return a;
}

JNIEXPORT jstring JNICALL Java_com_share64_core_NativeCrypto_deviceId(JNIEnv* env, jobject, jbyteArray priv) {
  const std::string k = to_bytes(env, priv);
  if (k.size() != s64::kKeyLen) return nullptr;
  s64::crypto::Identity id;
  s64::crypto::identity_from_private(id, reinterpret_cast<const uint8_t*>(k.data()));
  return from_utf8(env, s64::crypto::id_hex(id.id));
}

JNIEXPORT jobjectArray JNICALL Java_com_share64_core_NativeCrypto_probe(JNIEnv* env, jobject, jbyteArray priv,
                                                                       jstring own_name, jstring host, jint port,
                                                                       jint timeout_ms, jstring expect_id) {
  const std::string k = to_bytes(env, priv);
  if (k.size() != s64::kKeyLen) return probe_result(env, s64::Err::Internal, {});
  s64::PeerAuth out;
  const s64::Err e = s64::probe_peer(reinterpret_cast<const uint8_t*>(k.data()), to_utf8(env, own_name),
                                     to_utf8(env, host), static_cast<uint16_t>(port), timeout_ms,
                                     to_utf8(env, expect_id), out);
  return probe_result(env, e, out);
}

JNIEXPORT jobjectArray JNICALL Java_com_share64_core_NativeCrypto_pair(JNIEnv* env, jobject, jbyteArray priv,
                                                                      jstring own_name, jstring host, jint port,
                                                                      jint timeout_ms, jstring expect_id,
                                                                      jbyteArray secret) {
  const std::string k = to_bytes(env, priv);
  const std::string sec = to_bytes(env, secret);
  if (k.size() != s64::kKeyLen) return probe_result(env, s64::Err::Internal, {});
  s64::PeerAuth out;
  const s64::Err e = s64::pair_with_peer(reinterpret_cast<const uint8_t*>(k.data()), to_utf8(env, own_name),
                                         to_utf8(env, host), static_cast<uint16_t>(port), timeout_ms,
                                         to_utf8(env, expect_id), reinterpret_cast<const uint8_t*>(sec.data()),
                                         sec.size(), out);
  return probe_result(env, e, out);
}

}  // extern "C"
