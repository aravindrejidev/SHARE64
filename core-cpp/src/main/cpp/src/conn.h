// One TCP connection, plain until a handshake succeeds and encrypted after. Everything above the
// handshake (frames, chunks, acks) goes through send/recv here, so it never sees the difference.
#pragma once

#include <atomic>
#include <memory>

#include "net.h"
#include "secure.h"

namespace s64 {

class Conn {
 public:
  explicit Conn(int fd) : fd_(fd) {}
  int fd() const { return fd_; }

  Err send(const void* p, size_t n, const std::atomic<bool>& abort, bool more = false) {
    return sc_ ? sc_->send(fd_, p, n, abort, more) : net::send_all(fd_, p, n, abort, more);
  }
  Err recv(void* p, size_t n, const std::atomic<bool>& abort) {
    return sc_ ? sc_->recv(fd_, p, n, abort) : net::recv_all(fd_, p, n, abort);
  }

  // Call once, right after the handshake and before any other thread uses the connection.
  void secure_with(std::unique_ptr<SecureChannel> sc) { sc_ = std::move(sc); }
  bool secured() const { return sc_ != nullptr; }

 private:
  int fd_;
  std::unique_ptr<SecureChannel> sc_;
};

}  // namespace s64
