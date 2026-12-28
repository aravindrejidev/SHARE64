#include "protocol.h"

#include "conn.h"
#include "net.h"
#include "util.h"

namespace s64 {
namespace proto {

void put_header(uint8_t out[kHeaderSize], Msg type, uint32_t length, uint32_t aux) {
  put_le32(out, kMagic);
  out[4] = kProtoVersion;
  out[5] = static_cast<uint8_t>(type);
  out[6] = 0;
  out[7] = 0;
  put_le32(out + 8, length);
  put_le32(out + 12, aux);
}

Err send_frame(Conn& c, Msg type, uint32_t aux, const uint8_t* payload, uint32_t len,
               const std::atomic<bool>& abort) {
  uint8_t h[kHeaderSize];
  put_header(h, type, len, aux);
  Err e = c.send(h, sizeof h, abort, len > 0);
  if (e != Err::Ok || len == 0) return e;
  return c.send(payload, len, abort);
}

Err send_offer(Conn& c, const Offer& o, const std::atomic<bool>& abort) {
  Writer w;
  w.u64(o.id);
  w.u64(o.size);
  w.u32(o.chunk);
  w.u64(static_cast<uint64_t>(o.mtime_ms));
  w.str(o.name);
  if (o.group_id != 0) {
    w.u64(o.group_id);
    w.u32(o.group_files);
    w.u64(o.group_bytes);
    w.str(o.group_name);
    w.str(o.rel_dir);
  }
  if (!w.ok()) return Err::Internal;
  return send_frame(c, Msg::Offer, 0, w.data(), w.size(), abort);
}

Err send_accept(Conn& c, const Accept& a, const std::atomic<bool>& abort) {
  Writer w;
  w.u64(a.id);
  w.u64(a.resume);
  w.u32(a.caps);
  return send_frame(c, Msg::Accept, 0, w.data(), w.size(), abort);
}

Err send_fault(Conn& c, Msg type, Err code, const std::string& msg, const std::atomic<bool>& abort) {
  Writer w;
  w.u32(static_cast<uint32_t>(code));
  w.str(msg);
  if (!w.ok()) return Err::Internal;
  return send_frame(c, type, 0, w.data(), w.size(), abort);
}

Err send_ack(Conn& c, uint32_t idx, const std::atomic<bool>& abort) {
  return send_frame(c, Msg::Ack, idx, nullptr, 0, abort);
}

Err send_done(Conn& c, const uint8_t root[kHashLen], const std::atomic<bool>& abort) {
  return send_frame(c, Msg::Done, 0, root, kHashLen, abort);
}

bool decode_hello(const uint8_t* p, size_t n, Hello& out) {
  Reader r(p, n);
  out.caps = r.u32();
  out.device = r.str();
  return r.ok();
}

bool decode_offer(const uint8_t* p, size_t n, Offer& out) {
  Reader r(p, n);
  out.id = r.u64();
  out.size = r.u64();
  out.chunk = r.u32();
  out.mtime_ms = static_cast<int64_t>(r.u64());
  out.name = r.str();
  if (r.ok() && r.left() > 0) {  // a folder file: the group fields follow (a half-written trailer is an error)
    out.group_id = r.u64();
    out.group_files = r.u32();
    out.group_bytes = r.u64();
    out.group_name = r.str();
    out.rel_dir = r.str();
  }
  return r.ok();
}

bool decode_accept(const uint8_t* p, size_t n, Accept& out) {
  Reader r(p, n);
  out.id = r.u64();
  out.resume = r.u64();
  out.caps = r.left() >= 4 ? r.u32() : 0;  // older receivers send no capabilities
  return r.ok();
}

bool decode_fault(const uint8_t* p, size_t n, Fault& out) {
  Reader r(p, n);
  const uint32_t c = r.u32();
  out.msg = r.str();
  out.code = (c >= 1 && c <= static_cast<uint32_t>(Err::Internal)) ? static_cast<Err>(c) : Err::Rejected;
  return r.ok();
}

Err read_header(Conn& c, Header& h, const std::atomic<bool>& abort) {
  uint8_t b[kHeaderSize];
  Err e = c.recv(b, sizeof b, abort);
  if (e != Err::Ok) return e;
  if (get_le32(b) != kMagic) return Err::Protocol;
  h.version = b[4];
  h.type = b[5];
  h.flags = static_cast<uint16_t>(b[6] | (b[7] << 8));
  h.length = get_le32(b + 8);
  h.aux = get_le32(b + 12);
  if (h.version != kProtoVersion) return Err::Version;
  return Err::Ok;
}

Err read_expect(Conn& c, Msg want, Header& h, uint8_t* buf, size_t cap, const std::atomic<bool>& abort,
                std::string* fault_msg) {
  Err e = read_header(c, h, abort);
  if (e != Err::Ok) return e;
  if (h.length > cap) return Err::Protocol;
  if (h.length) {
    e = c.recv(buf, h.length, abort);
    if (e != Err::Ok) return e;
  }
  if (h.type == static_cast<uint8_t>(Msg::Error) || h.type == static_cast<uint8_t>(Msg::Reject)) {
    Fault f;
    decode_fault(buf, h.length, f);
    if (fault_msg) *fault_msg = f.msg;
    return f.code;
  }
  if (h.type != static_cast<uint8_t>(want)) return Err::Protocol;
  return Err::Ok;
}

}  // namespace proto
}  // namespace s64
