#include "share64/engine.h"

#include <fcntl.h>
#include <unistd.h>

#include <algorithm>

#include "receiver.h"
#include "sender.h"
#include "trust.h"

namespace s64 {
namespace {

Config sanitized(Config c) {
  c.chunk_size = std::min(std::max(c.chunk_size, kMinChunkSize), kMaxChunkSize);
  c.slots = std::min<uint32_t>(std::max<uint32_t>(c.slots, 2), 16);
  c.workers = std::min<uint32_t>(std::max<uint32_t>(c.workers, 1), 8);
  c.max_sessions = std::max<uint32_t>(c.max_sessions, 1);
  c.io_timeout_ms = std::max(c.io_timeout_ms, 1000);
  c.connect_timeout_ms = std::max(c.connect_timeout_ms, 500);
  c.done_timeout_ms = std::max(c.done_timeout_ms, 1000);
  c.retry_base_ms = std::max(c.retry_base_ms, 50);
  c.retry_max_ms = std::max(c.retry_max_ms, c.retry_base_ms);
  c.keepalive_idle_s = std::max(c.keepalive_idle_s, 1);
  c.keepalive_interval_s = std::max(c.keepalive_interval_s, 1);
  c.keepalive_count = std::max(c.keepalive_count, 1);
  c.offline_patience_ms = std::max(c.offline_patience_ms, 0);
  if (c.device_name.size() > 64) c.device_name.resize(64);
  return c;
}

std::string base_name(const std::string& p) {
  const size_t i = p.find_last_of('/');
  return i == std::string::npos ? p : p.substr(i + 1);
}

}  // namespace

namespace {
Config without_key(Config c) {
  c.identity_private.clear();  // the private key lives only in SecureContext, never in copied configs
  return c;
}
}  // namespace

Engine::Engine(const Config& cfg, EventSink* sink)
    : cfg_(sanitized(without_key(cfg))),
      sec_(new SecureContext(cfg.identity_private)),
      rx_(new Receiver(cfg_, sink, sec_.get())),
      tx_(new Sender(cfg_, sink, sec_.get())) {}

Engine::~Engine() {
  tx_->cancel_all();
  rx_->stop();
}

Err Engine::start_receiver(const std::string& save_dir, uint16_t port, uint16_t* bound) {
  return rx_->start(save_dir, port, bound);
}

void Engine::stop_receiver() { rx_->stop(); }

std::string Engine::device_id() const { return sec_->device_id(); }

void Engine::set_trusted(const std::vector<std::string>& ids) { sec_->set_trusted(ids); }
void Engine::set_blocked(const std::vector<std::string>& ids) { sec_->set_blocked(ids); }

void Engine::set_pairing_secret(const std::string& secret) { sec_->set_pairing_secret(secret); }

uint64_t Engine::send_file(const std::string& host, uint16_t port, const std::string& path,
                           const std::string& display_name, const std::string& peer_key, const GroupInfo& group) {
  const int fd = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
  return send_fd(host, port, fd, display_name.empty() ? base_name(path) : display_name, peer_key, group);
}

uint64_t Engine::send_fd(const std::string& host, uint16_t port, int fd, const std::string& display_name,
                         const std::string& peer_key, const GroupInfo& group) {
  return tx_->send(host, port, fd, display_name, peer_key, group);
}

void Engine::respond(uint64_t id, bool accept) { rx_->respond(id, accept); }

void Engine::cancel(uint64_t id) {
  tx_->cancel(id);
  rx_->cancel(id);
}

void Engine::network_changed(bool up, bool drop_connections) {
  tx_->set_network(up, drop_connections);
  if (drop_connections) rx_->drop_sessions("network lost");
}

size_t Engine::update_peer_address(const std::string& peer_key, const std::string& host, uint16_t port) {
  return tx_->update_peer(peer_key, host, port);
}

}  // namespace s64
