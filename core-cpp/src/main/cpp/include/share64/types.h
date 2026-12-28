// SHARE64 core engine - public types.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

namespace s64 {

constexpr uint32_t kMagic = 0x34365348u;  // wire bytes 48 53 36 34, little-endian
constexpr uint8_t kProtoVersion = 2;  // v2 = encrypted + authenticated (v1 was plain TCP)
constexpr uint32_t kDefaultChunkSize = 2u * 1024u * 1024u;
constexpr uint32_t kMinChunkSize = 64u * 1024u;
constexpr uint32_t kMaxChunkSize = 16u * 1024u * 1024u;
constexpr uint64_t kMaxChunks = 1ull << 22;  // bounds the resume hash table (128 MB worst case)
constexpr size_t kHashLen = 32;
constexpr uint16_t kDefaultPort = 52364;

enum class Direction : int { Send = 0, Receive = 1 };

enum class EventKind : int {
  Started = 0,        // connection accepted, streaming begins (done = resume offset)
  Progress = 1,       // throttled progress tick
  Retrying = 2,       // sender: link lost, will reconnect and resume
  Completed = 3,      // verified and finalized. name = final path (receiver), message = root hash hex
  Failed = 4,         // terminal failure (sender)
  Cancelled = 5,      // terminal cancel
  IncomingOffer = 6,  // receiver: waiting for accept/decline. name = file, message = sender device
  Listening = 7,      // receiver is listening (done = port)
  Interrupted = 8,    // receiver: link lost, partial data kept for resume
  PeerSeen = 9,       // receiver: a device just finished a handshake. name = its IPv4 address, message = its device name
  Paired = 10         // receiver: a device proved it scanned our pairing code. name = IPv4, message = device name
};

enum class Err : int {
  Ok = 0,
  Io = 1,
  Protocol = 2,
  HashMismatch = 3,
  Rejected = 4,
  Cancelled = 5,
  DiskFull = 6,
  Timeout = 7,
  Busy = 8,
  BadName = 9,
  Version = 10,
  NotFound = 11,
  Internal = 12,
  Auth = 13  // the other device is not who it claimed to be (identity or pairing proof wrong)
};

inline bool is_retryable(Err e) {
  return e == Err::Io || e == Err::Timeout || e == Err::HashMismatch || e == Err::Busy;
}

const char* err_name(Err e);

struct Config {
  uint32_t chunk_size = kDefaultChunkSize;  // sender decides; receiver follows the offer
  uint32_t slots = 4;                       // in-flight chunks (= window), each chunk_size bytes
  uint32_t workers = 2;                     // disk-read / hash-verify-write workers per transfer
  int connect_timeout_ms = 5000;
  int io_timeout_ms = 15000;                // no-progress timeout on a socket
  int done_timeout_ms = 60000;              // sender waits this long for receiver finalize
  int offer_timeout_ms = 60000;             // how long a user may take to accept
  int progress_interval_ms = 100;
  int max_retries = 60;                     // consecutive attempts without progress
  int retry_base_ms = 400;
  int retry_max_ms = 4000;
  // Socket-level heartbeat (TCP keep-alive): a silent peer is declared dead after
  // idle + interval * count seconds (6 s by default), long before the 15 s I/O timeout.
  int keepalive_idle_s = 3;
  int keepalive_interval_s = 1;
  int keepalive_count = 3;
  // While the host app reports "network down" a sender keeps waiting (without using up
  // max_retries) for this long before it gives up.
  int offline_patience_ms = 30 * 60 * 1000;
  uint32_t max_sessions = 8;                // concurrent incoming connections
  bool auto_accept = false;                 // accept from anyone without asking
  bool auto_accept_trusted = false;         // accept without asking, but only from paired (trusted) devices
  std::string device_name = "SHARE64";
  // Engine constructor input only (cleared before the config is shared with workers): the device's
  // 32-byte private key. Empty = generate a throwaway identity.
  std::string identity_private;
};

// A file that belongs to a folder being sent. The sender makes one transfer per file and tags each with the
// same group, so the receiver can ask the person once and show one card. Empty (id 0) for a single file.
struct GroupInfo {
  uint64_t id = 0;         // random, the same for every file of one folder send
  uint32_t files = 0;      // how many files the whole folder has
  uint64_t bytes = 0;      // how many bytes the whole folder has
  std::string name;        // the folder's own name ("Photos")
  std::string rel_dir;     // this file's folder inside it ("2024/trip"), empty for the top level
};

// Capability bits a receiver announces in its Accept.
constexpr uint32_t kCapFolders = 1u;

struct Event {
  EventKind kind = EventKind::Progress;
  uint64_t transfer_id = 0;
  Direction dir = Direction::Send;
  Err err = Err::Ok;
  int attempt = 0;
  uint64_t total = 0;
  uint64_t done = 0;      // bytes on the wire (smooth progress)
  uint64_t verified = 0;  // bytes confirmed by SHA-256 + receiver ACK
  uint64_t bps = 0;
  std::string name;
  std::string message;
  // Who is on the other end (receiver events): the id of their identity key, and whether we have paired
  // with it. Empty / false when unknown.
  std::string peer_id;
  bool trusted = false;
  // Receiver events that start a transfer (offer, started, completed): the folder this file belongs to,
  // already checked and cleaned, as "id US files US bytes US name US rel_dir" (US = 0x1f). Empty for a single file.
  std::string group;
};

// Called from native worker threads. Must be thread-safe and must not block.
class EventSink {
 public:
  virtual ~EventSink() = default;
  virtual void on_event(const Event& e) = 0;
};

}  // namespace s64
