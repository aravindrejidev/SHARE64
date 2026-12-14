// Per-engine security state shared by the sender and the receiver: this device's identity, the
// paired (trusted) devices and the pairing code currently on display.
#pragma once

#include <mutex>
#include <set>
#include <stdexcept>
#include <string>
#include <vector>

#include "secure.h"

namespace s64 {

class SecureContext {
 public:
  // priv32: the device's 32-byte private key, or empty to generate a throwaway identity (tests).
  explicit SecureContext(const std::string& priv32) {
    if (priv32.size() == kKeyLen) {
      crypto::identity_from_private(self, reinterpret_cast<const uint8_t*>(priv32.data()));
    } else if (!crypto::identity_generate(self)) {
      throw std::runtime_error("no secure random source");
    }
  }

  crypto::Identity self;

  std::string device_id() const { return crypto::id_hex(self.id); }

  bool is_trusted(const std::string& id_hex) const {
    std::lock_guard<std::mutex> g(mu_);
    return trusted_.count(id_hex) != 0;
  }
  void add_trusted(const std::string& id_hex) {
    std::lock_guard<std::mutex> g(mu_);
    trusted_.insert(id_hex);
  }
  void set_trusted(const std::vector<std::string>& ids) {
    std::lock_guard<std::mutex> g(mu_);
    trusted_.clear();
    for (const auto& id : ids) trusted_.insert(id);
  }

  // Blocked devices: the person never wants an offer from them. Checked right after the handshake.
  bool is_blocked(const std::string& id_hex) const {
    std::lock_guard<std::mutex> g(mu_);
    return blocked_.count(id_hex) != 0;
  }
  void set_blocked(const std::vector<std::string>& ids) {
    std::lock_guard<std::mutex> g(mu_);
    blocked_.clear();
    for (const auto& id : ids) blocked_.insert(id);
  }

  // The pairing code on display (empty = none). Devices that prove they scanned it become trusted.
  std::vector<uint8_t> pairing_secret() const {
    std::lock_guard<std::mutex> g(mu_);
    return secret_;
  }
  void set_pairing_secret(const std::string& s) {
    std::lock_guard<std::mutex> g(mu_);
    if (s.size() >= kPairSecretMin && s.size() <= kPairSecretMax) {
      secret_.assign(s.begin(), s.end());
    } else {
      secret_.clear();
    }
  }

 private:
  mutable std::mutex mu_;
  std::set<std::string> trusted_;
  std::set<std::string> blocked_;
  std::vector<uint8_t> secret_;
};

}  // namespace s64
