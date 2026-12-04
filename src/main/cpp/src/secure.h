// SHARE64 secure transport: device identity, authenticated key exchange, encrypted records.
//
// Built only from Monocypher primitives (X25519, XChaCha20-Poly1305, BLAKE2b); no hand-written crypto.
//
// Handshake: a Noise "XX" pattern (mutual authentication with static keys, both sides learn the
// other's identity) with XChaCha20-Poly1305 and BLAKE2b. It is Noise-*style*, not wire-compatible
// with standard Noise, which uses a different AEAD nonce layout.
//
//   -> e
//   <- e, ee, s, es          (+ payload: caps, device name)
//   -> s, se                 (+ payload: caps, device name, optional pairing proof)
//
// After the third message both sides share two traffic keys. Every byte after that travels in
// authenticated, encrypted records, and an outsider can neither read nor alter it undetected.
//
// A device's identity is an X25519 key pair. Its device id is a 128-bit hash of the public key, so
// an id seen in discovery or a QR code *commits* to the key: whoever answers must hold the private
// key, or the handshake fails.
#pragma once

#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "protocol.h"
#include "share64/types.h"

extern "C" {
// A path relative to this file, so every target that includes secure.h finds it, whatever its include paths.
#include "../third_party/monocypher/monocypher.h"
}

namespace s64 {

constexpr size_t kKeyLen = 32;
constexpr size_t kIdLen = 16;
constexpr size_t kTagLen = 16;
constexpr size_t kPairSecretMin = 16;
constexpr size_t kPairSecretMax = 64;
constexpr size_t kRecordMax = 64 * 1024;  // plaintext bytes per transport record

namespace crypto {

// Fills p with n bytes from the OS random source. False if the source cannot be read.
bool random_bytes(void* p, size_t n);

struct Identity {
  uint8_t priv[kKeyLen] = {0};
  uint8_t pub[kKeyLen] = {0};
  uint8_t id[kIdLen] = {0};
  ~Identity() { crypto_wipe(priv, sizeof priv); }
  Identity() = default;
  Identity(const Identity&) = default;
  Identity& operator=(const Identity&) = default;
};

void identity_from_private(Identity& out, const uint8_t priv[kKeyLen]);
bool identity_generate(Identity& out);
void derive_id(const uint8_t pub[kKeyLen], uint8_t id[kIdLen]);
std::string id_hex(const uint8_t id[kIdLen]);
// Accepts exactly 32 hex digits (any case).
bool id_from_hex(const std::string& hex, uint8_t id[kIdLen]);

}  // namespace crypto

// What a finished (or, for a probe, half-finished) handshake tells us about the other device.
struct PeerAuth {
  uint8_t pub[kKeyLen] = {0};
  uint8_t id[kIdLen] = {0};
  std::string id_hex;
  std::string device;
  uint32_t caps = 0;
  bool proof_ok = false;  // responder side: the initiator proved it scanned our pairing code
};

struct HandshakeOpts {
  const crypto::Identity* self = nullptr;
  std::string device_name;
  uint32_t caps = 0;
  // Initiator: the id the other device must have (16 bytes), or null to accept anyone.
  const uint8_t* expect_id = nullptr;
  // Initiator: prove knowledge of a pairing secret from a QR code (null = no proof).
  const uint8_t* pair_secret = nullptr;
  size_t pair_secret_len = 0;
  // Responder: the pairing secret currently on display (empty = none).
  std::vector<uint8_t> accept_secret;
};

class SecureChannel;

// Result codes: Ok; Auth (identity or proof wrong); Version (peer speaks protocol v1); Protocol
// (malformed handshake); Io / Timeout (network). `peer_v1` is set when the other side is a v1 device.
// probe_only (initiator): stop after the second message, which is enough to learn id and name.
Err handshake_initiator(int fd, const HandshakeOpts& o, PeerAuth& peer, bool probe_only,
                        const std::atomic<bool>& abort, std::unique_ptr<SecureChannel>* channel);
Err handshake_responder(int fd, const HandshakeOpts& o, PeerAuth& peer, const std::atomic<bool>& abort,
                        std::unique_ptr<SecureChannel>* channel, bool* peer_v1);
// Tell a v1 device (in v1 framing, so it can read it) that it must update.
void reject_v1_peer(int fd, const std::atomic<bool>& abort);

// Authenticated, encrypted record stream. One thread may send while another receives.
class SecureChannel {
 public:
  SecureChannel(const uint8_t send_key[kKeyLen], const uint8_t recv_key[kKeyLen]);
  ~SecureChannel();
  SecureChannel(const SecureChannel&) = delete;
  SecureChannel& operator=(const SecureChannel&) = delete;

  Err send(int fd, const void* p, size_t n, const std::atomic<bool>& abort, bool more);
  Err recv(int fd, void* p, size_t n, const std::atomic<bool>& abort);

 private:
  Err flush(int fd, const std::atomic<bool>& abort);
  Err send_record(int fd, const uint8_t* plain, size_t n, const std::atomic<bool>& abort);
  // Reads one record; decrypts into dst if it fits (dst_cap), otherwise into the internal buffer.
  Err read_record(int fd, uint8_t* dst, size_t dst_cap, size_t* direct, const std::atomic<bool>& abort);

  crypto_aead_ctx tx_;
  crypto_aead_ctx rx_;
  std::vector<uint8_t> tx_plain_;
  size_t tx_len_ = 0;
  std::vector<uint8_t> out_;      // length prefix + ciphertext + tag
  std::vector<uint8_t> in_;       // received ciphertext + tag
  std::vector<uint8_t> rx_plain_;
  size_t rx_pos_ = 0;
  size_t rx_len_ = 0;
};

// Standalone helpers for the host app (device list, QR codes): no engine, no transfer.
//   probe: connect, learn the other device's id and name (half handshake), disconnect.
//   pair:  full handshake including a pairing proof, so the other device learns it was us.
Err probe_peer(const uint8_t identity_priv[kKeyLen], const std::string& own_name, const std::string& host,
               uint16_t port, int timeout_ms, const std::string& expect_id_hex, PeerAuth& out);
Err pair_with_peer(const uint8_t identity_priv[kKeyLen], const std::string& own_name, const std::string& host,
                   uint16_t port, int timeout_ms, const std::string& expect_id_hex, const uint8_t* secret,
                   size_t secret_len, PeerAuth& out);


namespace detail {
// Exposed for known-answer tests only.
void hmac_blake2b(uint8_t out[64], const uint8_t key[64], const uint8_t* msg, size_t n);
void hkdf2(const uint8_t ck[64], const uint8_t* ikm, size_t ikm_len, uint8_t o1[64], uint8_t o2[64]);
void pairing_proof(uint8_t out[32], const uint8_t* secret, size_t secret_len, const uint8_t h[64]);
}  // namespace detail

}  // namespace s64
