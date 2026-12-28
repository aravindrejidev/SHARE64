// SHARE64 core engine facade: one Engine = one receiver listener + any number of outgoing transfers.
#pragma once

#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#include "share64/types.h"

namespace s64 {

class Receiver;
class Sender;
class SecureContext;

class Engine {
 public:
  // cfg.identity_private: this device's 32-byte private key (empty = a throwaway identity, for tests).
  // Throws std::runtime_error if the system has no secure random source.
  Engine(const Config& cfg, EventSink* sink);
  ~Engine();
  Engine(const Engine&) = delete;
  Engine& operator=(const Engine&) = delete;

  // Start listening. port 0 = ephemeral; the bound port is returned through *bound.
  Err start_receiver(const std::string& save_dir, uint16_t port, uint16_t* bound);
  void stop_receiver();

  // Sender. Returns the transfer id, or 0 on immediate failure (a Failed event is emitted).
  // peer_key: stable id of the target device (e.g. NSD service name) so resume survives IP changes.
  // group: set (id != 0) for a file of a folder; see GroupInfo.
  uint64_t send_file(const std::string& host, uint16_t port, const std::string& path,
                     const std::string& display_name, const std::string& peer_key,
                     const GroupInfo& group = GroupInfo());
  // Takes ownership of fd (e.g. ParcelFileDescriptor.detachFd()).
  uint64_t send_fd(const std::string& host, uint16_t port, int fd, const std::string& display_name,
                   const std::string& peer_key, const GroupInfo& group = GroupInfo());

  void respond(uint64_t id, bool accept);  // answer an IncomingOffer
  void cancel(uint64_t id);                // works for both directions

  // ---- identity and trust ----
  // The id of this device's identity key: 32 hex characters, safe to show and to put in a QR code.
  std::string device_id() const;
  // The devices we have paired with (ids as above). Replaces the whole set. Files from these devices can be
  // accepted automatically (Config::auto_accept_trusted) and are reported with trusted = true.
  void set_trusted(const std::vector<std::string>& ids);
  // The devices the person blocked (ids as above). Replaces the whole set. A blocked device is refused
  // before anything is shown to the person, even when auto-accept is on; it is never trusted or paired.
  void set_blocked(const std::vector<std::string>& ids);
  // The pairing code on display (a random 16..64 byte secret that is also in the QR code). A device that
  // scans the code proves it knows the secret and becomes trusted at once. Empty clears the code.
  void set_pairing_secret(const std::string& secret);

  // The host app tells the engine what the OS says about connectivity.
  //   up = false : the network is gone. Senders wait (without using up retries) until it is back.
  //   up = true  : the network is (back) up. Waiting senders reconnect immediately.
  //   drop_connections : live connections are probably dead (their address vanished). They are
  //                      closed at once instead of waiting for the keep-alive to notice; partial
  //                      data is kept and every transfer resumes from the last verified chunk.
  void network_changed(bool up, bool drop_connections);

  // A peer re-appeared under a new address (hotspot restarted, DHCP lease changed): running sends
  // to peer_key use host:port from their next attempt on. Returns how many transfers were updated.
  size_t update_peer_address(const std::string& peer_key, const std::string& host, uint16_t port);

 private:
  Config cfg_;
  std::unique_ptr<SecureContext> sec_;
  std::unique_ptr<Receiver> rx_;
  std::unique_ptr<Sender> tx_;
};

}  // namespace s64
