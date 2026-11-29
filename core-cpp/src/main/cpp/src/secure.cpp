#include "secure.h"

#include <fcntl.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cstring>

#include "net.h"
#include "util.h"

namespace s64 {
namespace crypto {

bool random_bytes(void* p, size_t n) {
  const int fd = ::open("/dev/urandom", O_RDONLY | O_CLOEXEC);
  if (fd < 0) return false;
  uint8_t* d = static_cast<uint8_t*>(p);
  size_t got = 0;
  while (got < n) {
    const ssize_t r = ::read(fd, d + got, n - got);
    if (r < 0 && errno == EINTR) continue;
    if (r <= 0) {
      ::close(fd);
      return false;
    }
    got += static_cast<size_t>(r);
  }
  ::close(fd);
  return true;
}

void derive_id(const uint8_t pub[kKeyLen], uint8_t id[kIdLen]) {
  static const char kDomain[] = "SHARE64 device id v1";
  crypto_blake2b_keyed(id, kIdLen, reinterpret_cast<const uint8_t*>(kDomain), sizeof kDomain - 1, pub, kKeyLen);
}

void identity_from_private(Identity& out, const uint8_t priv[kKeyLen]) {
  std::memcpy(out.priv, priv, kKeyLen);
  crypto_x25519_public_key(out.pub, out.priv);
  derive_id(out.pub, out.id);
}

bool identity_generate(Identity& out) {
  uint8_t priv[kKeyLen];
  if (!random_bytes(priv, sizeof priv)) return false;
  identity_from_private(out, priv);
  crypto_wipe(priv, sizeof priv);
  return true;
}

std::string id_hex(const uint8_t id[kIdLen]) { return to_hex(id, kIdLen); }

bool id_from_hex(const std::string& hex, uint8_t id[kIdLen]) {
  if (hex.size() != kIdLen * 2) return false;
  auto nib = [](char c) -> int {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return -1;
  };
  for (size_t i = 0; i < kIdLen; ++i) {
    const int hi = nib(hex[2 * i]);
    const int lo = nib(hex[2 * i + 1]);
    if (hi < 0 || lo < 0) return false;
    id[i] = static_cast<uint8_t>((hi << 4) | lo);
  }
  return true;
}

}  // namespace crypto

// Primitives built from BLAKE2b, kept out of the anonymous namespace so known-answer tests can reach them.
namespace detail {

constexpr size_t kHashLen64 = 64;  // BLAKE2b-512

// HMAC-BLAKE2b exactly as the Noise specification defines it (block size 128).
void hmac_blake2b(uint8_t out[kHashLen64], const uint8_t key[kHashLen64], const uint8_t* msg, size_t n) {
  uint8_t k[128] = {0};
  std::memcpy(k, key, kHashLen64);
  uint8_t pad[128];
  uint8_t inner[kHashLen64];
  crypto_blake2b_ctx c;
  for (size_t i = 0; i < sizeof pad; ++i) pad[i] = k[i] ^ 0x36;
  crypto_blake2b_init(&c, kHashLen64);
  crypto_blake2b_update(&c, pad, sizeof pad);
  if (n) crypto_blake2b_update(&c, msg, n);
  crypto_blake2b_final(&c, inner);
  for (size_t i = 0; i < sizeof pad; ++i) pad[i] = k[i] ^ 0x5c;
  crypto_blake2b_init(&c, kHashLen64);
  crypto_blake2b_update(&c, pad, sizeof pad);
  crypto_blake2b_update(&c, inner, sizeof inner);
  crypto_blake2b_final(&c, out);
  crypto_wipe(k, sizeof k);
  crypto_wipe(pad, sizeof pad);
  crypto_wipe(inner, sizeof inner);
}

// Noise HKDF with two outputs.
void hkdf2(const uint8_t ck[kHashLen64], const uint8_t* ikm, size_t ikm_len, uint8_t o1[kHashLen64],
           uint8_t o2[kHashLen64]) {
  uint8_t temp[kHashLen64];
  hmac_blake2b(temp, ck, ikm, ikm_len);
  const uint8_t one = 1;
  hmac_blake2b(o1, temp, &one, 1);
  uint8_t buf[kHashLen64 + 1];
  std::memcpy(buf, o1, kHashLen64);
  buf[kHashLen64] = 2;
  hmac_blake2b(o2, temp, buf, sizeof buf);
  crypto_wipe(temp, sizeof temp);
  crypto_wipe(buf, sizeof buf);
}

const uint8_t* proof_label() {
  static const char kLabel[] = "SHARE64-pair-v1";
  return reinterpret_cast<const uint8_t*>(kLabel);
}
constexpr size_t kProofLabelLen = sizeof("SHARE64-pair-v1") - 1;

// proof = BLAKE2b-256 keyed with the pairing secret over (label || handshake hash).
void pairing_proof(uint8_t out[32], const uint8_t* secret, size_t secret_len, const uint8_t h[kHashLen64]) {
  uint8_t msg[kProofLabelLen + kHashLen64];
  std::memcpy(msg, proof_label(), kProofLabelLen);
  std::memcpy(msg + kProofLabelLen, h, kHashLen64);
  crypto_blake2b_keyed(out, 32, secret, secret_len, msg, sizeof msg);
}

}  // namespace detail

namespace {

using detail::hkdf2;
using detail::hmac_blake2b;
using detail::kHashLen64;
using detail::pairing_proof;

constexpr size_t kHsMax = 1024;  // largest handshake frame we accept

// Noise SymmetricState + CipherState.
struct Sym {
  uint8_t ck[kHashLen64];
  uint8_t h[kHashLen64];
  uint8_t k[kKeyLen];
  bool has_k = false;
  uint64_t n = 0;

  void init(const char* name, const uint8_t* prologue, size_t prologue_len) {
    const size_t len = std::strlen(name);  // always <= 64 here
    std::memset(h, 0, sizeof h);
    std::memcpy(h, name, std::min(len, sizeof h));
    std::memcpy(ck, h, sizeof ck);
    std::memset(k, 0, sizeof k);
    has_k = false;
    n = 0;
    mix_hash(prologue, prologue_len);
  }

  void mix_hash(const uint8_t* d, size_t len) {
    crypto_blake2b_ctx c;
    crypto_blake2b_init(&c, kHashLen64);
    crypto_blake2b_update(&c, h, sizeof h);
    if (len) crypto_blake2b_update(&c, d, len);
    crypto_blake2b_final(&c, h);
  }

  void mix_key(const uint8_t ikm[kKeyLen]) {
    uint8_t o1[kHashLen64], o2[kHashLen64];
    hkdf2(ck, ikm, kKeyLen, o1, o2);
    std::memcpy(ck, o1, sizeof ck);
    std::memcpy(k, o2, kKeyLen);  // truncated to 32 bytes
    has_k = true;
    n = 0;
    crypto_wipe(o1, sizeof o1);
    crypto_wipe(o2, sizeof o2);
  }

  void nonce(uint8_t out[24]) const {
    std::memset(out, 0, 24);
    for (int i = 0; i < 8; ++i) out[16 + i] = static_cast<uint8_t>(n >> (8 * i));
  }

  // Writes len (+16 once a key exists) bytes to out; returns that size.
  size_t encrypt_and_hash(const uint8_t* pt, size_t len, uint8_t* out) {
    if (!has_k) {
      if (len) std::memcpy(out, pt, len);
      mix_hash(out, len);
      return len;
    }
    uint8_t nc[24];
    nonce(nc);
    crypto_aead_lock(out, out + len, k, nc, h, sizeof h, pt, len);
    mix_hash(out, len + kTagLen);
    ++n;
    return len + kTagLen;
  }

  bool decrypt_and_hash(const uint8_t* ct, size_t len, uint8_t* out, size_t* out_len) {
    if (!has_k) {
      if (len) std::memcpy(out, ct, len);
      mix_hash(ct, len);
      *out_len = len;
      return true;
    }
    if (len < kTagLen) return false;
    uint8_t nc[24];
    nonce(nc);
    if (crypto_aead_unlock(out, ct + len - kTagLen, k, nc, h, sizeof h, ct, len - kTagLen) != 0) return false;
    mix_hash(ct, len);
    ++n;
    *out_len = len - kTagLen;
    return true;
  }

  void split(uint8_t k1[kKeyLen], uint8_t k2[kKeyLen]) const {
    uint8_t o1[kHashLen64], o2[kHashLen64];
    hkdf2(ck, nullptr, 0, o1, o2);
    std::memcpy(k1, o1, kKeyLen);
    std::memcpy(k2, o2, kKeyLen);
    crypto_wipe(o1, sizeof o1);
    crypto_wipe(o2, sizeof o2);
  }

  void wipe() { crypto_wipe(this, sizeof *this); }
};

constexpr char kProtocolName[] = "SHARE64-Noise_XX_25519_XChaChaPoly_BLAKE2b_v2";
constexpr char kPrologue[] = "SHARE64/2";

// X25519 that refuses the all-zero result a low-order public key would give.
bool dh(uint8_t out[kKeyLen], const uint8_t priv[kKeyLen], const uint8_t pub[kKeyLen]) {
  static const uint8_t kZero[kKeyLen] = {0};
  crypto_x25519(out, priv, pub);
  return crypto_verify32(out, kZero) != 0;
}

struct Ephemeral {
  uint8_t priv[kKeyLen];
  uint8_t pub[kKeyLen];
  bool make() {
    if (!crypto::random_bytes(priv, sizeof priv)) return false;
    crypto_x25519_public_key(pub, priv);
    return true;
  }
  ~Ephemeral() { crypto_wipe(priv, sizeof priv); }
};

// ---- handshake framing: the three messages travel as ordinary frames with their own types ----

Err send_hs(int fd, proto::Msg type, const uint8_t* payload, size_t n, const std::atomic<bool>& ab) {
  uint8_t head[proto::kHeaderSize];
  proto::put_header(head, type, static_cast<uint32_t>(n), 0);
  Err e = net::send_all(fd, head, sizeof head, ab, n > 0);
  if (e != Err::Ok || n == 0) return e;
  return net::send_all(fd, payload, n, ab);
}

// A v1 device answers a v2 handshake by closing; a v2 device receiving a v1 hello learns that here.
Err recv_hs(int fd, proto::Msg want, uint8_t* buf, size_t cap, size_t* n, const std::atomic<bool>& ab,
            bool* peer_v1) {
  uint8_t head[proto::kHeaderSize];
  Err e = net::recv_all(fd, head, sizeof head, ab);
  if (e != Err::Ok) return e;
  if (get_le32(head) != kMagic) return Err::Protocol;
  const uint8_t version = head[4];
  const uint8_t type = head[5];
  const uint32_t len = get_le32(head + 8);
  if (version != kProtoVersion) {
    if (peer_v1 && version == 1) *peer_v1 = true;
    return Err::Version;
  }
  if (type != static_cast<uint8_t>(want)) return Err::Protocol;
  if (len > cap) return Err::Protocol;
  if (len) {
    e = net::recv_all(fd, buf, len, ab);
    if (e != Err::Ok) return e;
  }
  *n = len;
  return Err::Ok;
}

void send_v1_reject(int fd, const std::atomic<bool>& ab) {
  proto::Writer w;
  w.u32(static_cast<uint32_t>(Err::Version));
  w.str("Update SHARE64 on this device: it now needs an encrypted connection");
  uint8_t head[proto::kHeaderSize];
  put_le32(head, kMagic);
  head[4] = 1;  // v1 framing, so an old sender can read the reason
  head[5] = static_cast<uint8_t>(proto::Msg::Reject);
  head[6] = head[7] = 0;
  put_le32(head + 8, w.size());
  put_le32(head + 12, 0);
  net::send_all(fd, head, sizeof head, ab, true);
  net::send_all(fd, w.data(), w.size(), ab);
}

// payload = caps u32 | device str | flags u8 | [proof 32]
size_t encode_payload(uint8_t* out, size_t cap, const HandshakeOpts& o, const uint8_t* proof) {
  proto::Writer w;
  w.u32(o.caps);
  w.str(o.device_name);
  w.u8(proof ? 1 : 0);
  if (proof) w.raw(proof, 32);
  if (!w.ok() || w.size() > cap) return 0;
  std::memcpy(out, w.data(), w.size());
  return w.size();
}

bool decode_payload(const uint8_t* p, size_t n, PeerAuth& peer, uint8_t proof[32], bool* has_proof) {
  proto::Reader r(p, n);
  peer.caps = r.u32();
  peer.device = r.str();
  const uint8_t flags = r.u8();
  *has_proof = (flags & 1) != 0;
  if (*has_proof) r.raw(proof, 32);
  return r.ok() && r.at_end();
}

void fill_peer(PeerAuth& peer, const uint8_t pub[kKeyLen]) {
  std::memcpy(peer.pub, pub, kKeyLen);
  crypto::derive_id(pub, peer.id);
  peer.id_hex = crypto::id_hex(peer.id);
}

}  // namespace

// ============================================================================================
// Handshake
// ============================================================================================

Err handshake_initiator(int fd, const HandshakeOpts& o, PeerAuth& peer, bool probe_only,
                        const std::atomic<bool>& ab, std::unique_ptr<SecureChannel>* channel) {
  if (!o.self) return Err::Internal;
  Sym sym;
  sym.init(kProtocolName, reinterpret_cast<const uint8_t*>(kPrologue), sizeof kPrologue - 1);
  struct Wipe {
    Sym& s;
    ~Wipe() { s.wipe(); }
  } wipe{sym};

  Ephemeral e;
  if (!e.make()) return Err::Internal;
  uint8_t buf[kHsMax];
  uint8_t dhout[kKeyLen];
  struct WipeDh {
    uint8_t* p;
    ~WipeDh() { crypto_wipe(p, kKeyLen); }
  } wipe_dh{dhout};

  // -> e
  sym.mix_hash(e.pub, kKeyLen);
  sym.encrypt_and_hash(nullptr, 0, buf);  // empty payload, no key yet: only mixes the hash
  Err err = send_hs(fd, proto::Msg::Hs1, e.pub, kKeyLen, ab);
  if (err != Err::Ok) return err;

  // <- e, ee, s, es
  size_t n = 0;
  err = recv_hs(fd, proto::Msg::Hs2, buf, sizeof buf, &n, ab, nullptr);
  if (err != Err::Ok) return err;
  if (n < kKeyLen + kKeyLen + kTagLen + kTagLen) return Err::Protocol;
  uint8_t re[kKeyLen];
  std::memcpy(re, buf, kKeyLen);  // copy: buf is reused for message 3
  sym.mix_hash(re, kKeyLen);
  if (!dh(dhout, e.priv, re)) return Err::Auth;
  sym.mix_key(dhout);
  uint8_t rs[kKeyLen + kTagLen];  // room for the unkeyed path too: never write past the buffer
  size_t got = 0;
  if (!sym.decrypt_and_hash(buf + kKeyLen, kKeyLen + kTagLen, rs, &got) || got != kKeyLen) return Err::Auth;
  if (!dh(dhout, e.priv, rs)) return Err::Auth;
  sym.mix_key(dhout);
  uint8_t pay[kHsMax];
  size_t pay_len = 0;
  const size_t off = kKeyLen + kKeyLen + kTagLen;
  if (!sym.decrypt_and_hash(buf + off, n - off, pay, &pay_len)) return Err::Auth;
  uint8_t ignored_proof[32];
  bool ignored = false;
  if (!decode_payload(pay, pay_len, peer, ignored_proof, &ignored)) return Err::Protocol;
  fill_peer(peer, rs);
  if (o.expect_id && crypto_verify16(o.expect_id, peer.id) != 0) return Err::Auth;  // wrong device answered
  if (probe_only) return Err::Ok;

  // -> s, se
  size_t w = sym.encrypt_and_hash(o.self->pub, kKeyLen, buf);  // 48 bytes
  if (!dh(dhout, o.self->priv, re)) return Err::Auth;
  sym.mix_key(dhout);
  uint8_t proof[32];
  const uint8_t* proof_ptr = nullptr;
  if (o.pair_secret && o.pair_secret_len >= kPairSecretMin) {
    pairing_proof(proof, o.pair_secret, o.pair_secret_len, sym.h);
    proof_ptr = proof;
  }
  uint8_t plain[kHsMax];
  const size_t plain_len = encode_payload(plain, sizeof plain, o, proof_ptr);
  if (plain_len == 0) return Err::Internal;
  w += sym.encrypt_and_hash(plain, plain_len, buf + w);
  err = send_hs(fd, proto::Msg::Hs3, buf, w, ab);
  if (err != Err::Ok) return err;

  uint8_t k_send[kKeyLen], k_recv[kKeyLen];
  sym.split(k_send, k_recv);  // initiator sends with k1, receives with k2
  if (channel) *channel = std::make_unique<SecureChannel>(k_send, k_recv);
  crypto_wipe(k_send, sizeof k_send);
  crypto_wipe(k_recv, sizeof k_recv);
  return Err::Ok;
}

Err handshake_responder(int fd, const HandshakeOpts& o, PeerAuth& peer, const std::atomic<bool>& ab,
                        std::unique_ptr<SecureChannel>* channel, bool* peer_v1) {
  if (!o.self) return Err::Internal;
  Sym sym;
  sym.init(kProtocolName, reinterpret_cast<const uint8_t*>(kPrologue), sizeof kPrologue - 1);
  struct Wipe {
    Sym& s;
    ~Wipe() { s.wipe(); }
  } wipe{sym};

  uint8_t buf[kHsMax];
  uint8_t dhout[kKeyLen];
  struct WipeDh {
    uint8_t* p;
    ~WipeDh() { crypto_wipe(p, kKeyLen); }
  } wipe_dh{dhout};

  // -> e
  size_t n = 0;
  Err err = recv_hs(fd, proto::Msg::Hs1, buf, sizeof buf, &n, ab, peer_v1);
  if (err != Err::Ok) return err;
  if (n != kKeyLen) return Err::Protocol;
  uint8_t re[kKeyLen];
  std::memcpy(re, buf, kKeyLen);
  sym.mix_hash(re, kKeyLen);
  sym.encrypt_and_hash(nullptr, 0, buf);

  // <- e, ee, s, es
  Ephemeral e;
  if (!e.make()) return Err::Internal;
  sym.mix_hash(e.pub, kKeyLen);
  if (!dh(dhout, e.priv, re)) return Err::Auth;
  sym.mix_key(dhout);
  std::memcpy(buf, e.pub, kKeyLen);
  size_t w = kKeyLen;
  w += sym.encrypt_and_hash(o.self->pub, kKeyLen, buf + w);
  if (!dh(dhout, o.self->priv, re)) return Err::Auth;
  sym.mix_key(dhout);
  uint8_t plain[kHsMax];
  const size_t plain_len = encode_payload(plain, sizeof plain, o, nullptr);
  if (plain_len == 0) return Err::Internal;
  w += sym.encrypt_and_hash(plain, plain_len, buf + w);
  err = send_hs(fd, proto::Msg::Hs2, buf, w, ab);
  if (err != Err::Ok) return err;

  // -> s, se
  err = recv_hs(fd, proto::Msg::Hs3, buf, sizeof buf, &n, ab, nullptr);
  if (err != Err::Ok) return err;
  if (n < kKeyLen + kTagLen + kTagLen) return Err::Protocol;
  uint8_t rs[kKeyLen + kTagLen];  // room for the unkeyed path too: never write past the buffer
  size_t got = 0;
  if (!sym.decrypt_and_hash(buf, kKeyLen + kTagLen, rs, &got) || got != kKeyLen) return Err::Auth;
  if (!dh(dhout, e.priv, rs)) return Err::Auth;
  sym.mix_key(dhout);
  uint8_t expected[32];
  const bool can_pair = o.accept_secret.size() >= kPairSecretMin;
  if (can_pair) pairing_proof(expected, o.accept_secret.data(), o.accept_secret.size(), sym.h);
  uint8_t pay[kHsMax];
  size_t pay_len = 0;
  if (!sym.decrypt_and_hash(buf + kKeyLen + kTagLen, n - (kKeyLen + kTagLen), pay, &pay_len)) return Err::Auth;
  uint8_t proof[32] = {0};
  bool has_proof = false;
  if (!decode_payload(pay, pay_len, peer, proof, &has_proof)) return Err::Protocol;
  fill_peer(peer, rs);
  peer.proof_ok = can_pair && has_proof && crypto_verify32(proof, expected) == 0;

  uint8_t k_recv[kKeyLen], k_send[kKeyLen];
  sym.split(k_recv, k_send);  // responder receives with k1, sends with k2
  if (channel) *channel = std::make_unique<SecureChannel>(k_send, k_recv);
  crypto_wipe(k_send, sizeof k_send);
  crypto_wipe(k_recv, sizeof k_recv);
  return Err::Ok;
}

// A responder-side convenience used by the receiver: after a v1 hello it explains itself in v1 framing.
void reject_v1_peer(int fd, const std::atomic<bool>& ab) { send_v1_reject(fd, ab); }

// ============================================================================================
// Encrypted records
// ============================================================================================

SecureChannel::SecureChannel(const uint8_t send_key[kKeyLen], const uint8_t recv_key[kKeyLen]) {
  const uint8_t zero_nonce[24] = {0};  // each direction has its own key, so a fixed start is safe
  crypto_aead_init_x(&tx_, send_key, zero_nonce);
  crypto_aead_init_x(&rx_, recv_key, zero_nonce);
  tx_plain_.resize(kRecordMax);
  out_.resize(4 + kRecordMax + kTagLen);
  in_.resize(kRecordMax + kTagLen);
  rx_plain_.resize(kRecordMax);
}

SecureChannel::~SecureChannel() {
  crypto_wipe(&tx_, sizeof tx_);
  crypto_wipe(&rx_, sizeof rx_);
  crypto_wipe(tx_plain_.data(), tx_plain_.size());
  crypto_wipe(rx_plain_.data(), rx_plain_.size());
}

Err SecureChannel::send_record(int fd, const uint8_t* plain, size_t n, const std::atomic<bool>& ab) {
  put_le32(out_.data(), static_cast<uint32_t>(n + kTagLen));
  crypto_aead_write(&tx_, out_.data() + 4, out_.data() + 4 + n, out_.data(), 4, plain, n);
  return net::send_all(fd, out_.data(), 4 + n + kTagLen, ab, false);
}

Err SecureChannel::flush(int fd, const std::atomic<bool>& ab) {
  if (tx_len_ == 0) return Err::Ok;
  const size_t n = tx_len_;
  tx_len_ = 0;
  return send_record(fd, tx_plain_.data(), n, ab);
}

Err SecureChannel::send(int fd, const void* p, size_t n, const std::atomic<bool>& ab, bool more) {
  const uint8_t* s = static_cast<const uint8_t*>(p);
  while (n) {
    if (tx_len_ == 0 && n >= kRecordMax) {  // big write: encrypt straight from the caller's buffer
      const Err e = send_record(fd, s, kRecordMax, ab);
      if (e != Err::Ok) return e;
      s += kRecordMax;
      n -= kRecordMax;
      continue;
    }
    const size_t take = std::min(n, kRecordMax - tx_len_);
    std::memcpy(tx_plain_.data() + tx_len_, s, take);
    tx_len_ += take;
    s += take;
    n -= take;
    if (tx_len_ == kRecordMax) {
      const Err e = flush(fd, ab);
      if (e != Err::Ok) return e;
    }
  }
  return more ? Err::Ok : flush(fd, ab);
}

Err SecureChannel::read_record(int fd, uint8_t* dst, size_t dst_cap, size_t* direct,
                               const std::atomic<bool>& ab) {
  uint8_t head[4];
  Err e = net::recv_all(fd, head, sizeof head, ab);
  if (e != Err::Ok) return e;
  const uint32_t len = get_le32(head);
  // A length outside the legal range means the stream is damaged: same class as a failed tag.
  if (len <= kTagLen || len > kRecordMax + kTagLen) return Err::HashMismatch;
  e = net::recv_all(fd, in_.data(), len, ab);
  if (e != Err::Ok) return e;
  const size_t plain_len = len - kTagLen;
  const uint8_t* mac = in_.data() + plain_len;
  if (plain_len <= dst_cap) {
    if (crypto_aead_read(&rx_, dst, mac, head, sizeof head, in_.data(), plain_len) != 0) return Err::HashMismatch;
    *direct = plain_len;
  } else {
    if (crypto_aead_read(&rx_, rx_plain_.data(), mac, head, sizeof head, in_.data(), plain_len) != 0)
      return Err::HashMismatch;
    rx_pos_ = 0;
    rx_len_ = plain_len;
    *direct = 0;
  }
  return Err::Ok;
}

Err SecureChannel::recv(int fd, void* p, size_t n, const std::atomic<bool>& ab) {
  uint8_t* d = static_cast<uint8_t*>(p);
  while (n) {
    if (rx_pos_ < rx_len_) {
      const size_t take = std::min(n, rx_len_ - rx_pos_);
      std::memcpy(d, rx_plain_.data() + rx_pos_, take);
      rx_pos_ += take;
      d += take;
      n -= take;
      continue;
    }
    size_t direct = 0;
    const Err e = read_record(fd, d, n, &direct, ab);
    if (e != Err::Ok) return e;
    d += direct;
    n -= direct;
  }
  return Err::Ok;
}

// ============================================================================================
// Host-app helpers
// ============================================================================================

namespace {

Err run_client_handshake(const uint8_t identity_priv[kKeyLen], const std::string& own_name,
                         const std::string& host, uint16_t port, int timeout_ms,
                         const std::string& expect_id_hex, const uint8_t* secret, size_t secret_len,
                         bool probe_only, PeerAuth& out) {
  crypto::Identity self;
  crypto::identity_from_private(self, identity_priv);
  uint8_t expect[kIdLen];
  const bool has_expect = !expect_id_hex.empty();
  if (has_expect && !crypto::id_from_hex(expect_id_hex, expect)) return Err::Protocol;
  const std::atomic<bool> never{false};
  Err e = Err::Ok;
  const int fd = net::connect_tcp(host, port, timeout_ms, never, e);
  if (fd < 0) return e;
  net::tune(fd, timeout_ms);
  HandshakeOpts o;
  o.self = &self;
  o.device_name = own_name;
  o.expect_id = has_expect ? expect : nullptr;
  o.pair_secret = secret;
  o.pair_secret_len = secret_len;
  e = handshake_initiator(fd, o, out, probe_only, never, nullptr);
  ::close(fd);
  return e;
}

}  // namespace

Err probe_peer(const uint8_t identity_priv[kKeyLen], const std::string& own_name, const std::string& host,
               uint16_t port, int timeout_ms, const std::string& expect_id_hex, PeerAuth& out) {
  return run_client_handshake(identity_priv, own_name, host, port, timeout_ms, expect_id_hex, nullptr, 0, true, out);
}

Err pair_with_peer(const uint8_t identity_priv[kKeyLen], const std::string& own_name, const std::string& host,
                   uint16_t port, int timeout_ms, const std::string& expect_id_hex, const uint8_t* secret,
                   size_t secret_len, PeerAuth& out) {
  if (!secret || secret_len < kPairSecretMin || secret_len > kPairSecretMax) return Err::Protocol;
  return run_client_handshake(identity_priv, own_name, host, port, timeout_ms, expect_id_hex, secret, secret_len,
                              false, out);
}

}  // namespace s64
