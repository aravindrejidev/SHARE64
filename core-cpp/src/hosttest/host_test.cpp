// Host-side test suite for the SHARE64 engine: loopback transfers with fault injection.
//   cmake -S core-cpp/src/main/cpp -B build && cmake --build build && ./build/share64_host_test
#include <algorithm>
#include <arpa/inet.h>
#include <poll.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "../main/cpp/src/conn.h"
#include "../main/cpp/src/net.h"
#include "../main/cpp/src/protocol.h"
#include "../main/cpp/src/secure.h"
#include "share64/engine.h"
#include "share64/sha256.h"

using namespace s64;

static int g_fail = 0;
#define CHECK(cond, ...)                                              \
  do {                                                                \
    if (!(cond)) {                                                    \
      ++g_fail;                                                       \
      std::printf("  FAIL %s:%d  %s  ", __FILE__, __LINE__, #cond);   \
      std::printf(__VA_ARGS__);                                       \
      std::printf("\n");                                              \
    }                                                                 \
  } while (0)

static std::string hex(const uint8_t* d, size_t n) {
  static const char* k = "0123456789abcdef";
  std::string s;
  for (size_t i = 0; i < n; ++i) { s += k[d[i] >> 4]; s += k[d[i] & 15]; }
  return s;
}

// ---------------------------------------------------------------- event collector
struct Sink : EventSink {
  std::mutex m;
  std::condition_variable cv;
  std::vector<Event> ev;
  void on_event(const Event& e) override {
    { std::lock_guard<std::mutex> g(m); ev.push_back(e); }
    cv.notify_all();
  }
  bool wait(EventKind k, int ms, Event* out = nullptr) {
    std::unique_lock<std::mutex> lk(m);
    return cv.wait_for(lk, std::chrono::milliseconds(ms), [&] {
      for (auto& e : ev) if (e.kind == k) { if (out) *out = e; return true; }
      return false;
    });
  }
  bool wait_pred(int ms, bool (*p)(const Event&), Event* out = nullptr) {
    std::unique_lock<std::mutex> lk(m);
    return cv.wait_for(lk, std::chrono::milliseconds(ms), [&] {
      for (auto& e : ev) if (p(e)) { if (out) *out = e; return true; }
      return false;
    });
  }
  size_t count(EventKind k) {
    std::lock_guard<std::mutex> g(m);
    size_t n = 0;
    for (auto& e : ev) if (e.kind == k) ++n;
    return n;
  }
  bool has_started_with_progress() {
    std::lock_guard<std::mutex> g(m);
    for (auto& e : ev) if (e.kind == EventKind::Started && e.done > 0) return true;
    return false;
  }
  bool has_err(EventKind k, Err err) {
    std::lock_guard<std::mutex> g(m);
    for (auto& e : ev) if (e.kind == k && e.err == err) return true;
    return false;
  }
};

// ---------------------------------------------------------------- loopback fault-injection proxy
struct Proxy {
  int lfd = -1;
  uint16_t port = 0, target = 0;
  std::vector<uint64_t> kill_after;  // per connection: kill after this many client->server bytes (0 = never)
  int64_t flip_offset = -1;          // connection #0: flip one bit at this client->server offset
  std::atomic<int> throttle_us{0};
  std::atomic<bool> stop{false};
  std::atomic<int> conns{0};
  std::thread th;
  std::mutex m;
  std::vector<std::thread> mgr;

  void start(uint16_t tgt) {
    target = tgt;
    lfd = ::socket(AF_INET, SOCK_STREAM, 0);
    int one = 1;
    setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
    sockaddr_in a{};
    a.sin_family = AF_INET;
    a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    ::bind(lfd, (sockaddr*)&a, sizeof a);
    ::listen(lfd, 8);
    socklen_t sl = sizeof a;
    getsockname(lfd, (sockaddr*)&a, &sl);
    port = ntohs(a.sin_port);
    th = std::thread([this] { loop(); });
  }
  void loop() {
    while (!stop) {
      pollfd p{lfd, POLLIN, 0};
      if (::poll(&p, 1, 100) <= 0) continue;
      int c = ::accept(lfd, nullptr, nullptr);
      if (c < 0) continue;
      int s = ::socket(AF_INET, SOCK_STREAM, 0);
      sockaddr_in a{};
      a.sin_family = AF_INET;
      a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
      a.sin_port = htons(target);
      if (::connect(s, (sockaddr*)&a, sizeof a) != 0) { ::close(c); ::close(s); continue; }
      const int k = conns++;
      const uint64_t limit = (size_t)k < kill_after.size() ? kill_after[k] : 0;
      const int64_t flip = k == 0 ? flip_offset : -1;
      std::lock_guard<std::mutex> g(m);
      mgr.emplace_back([=] { relay_pair(c, s, limit, flip); });
    }
  }
  void relay_pair(int c, int s, uint64_t limit, int64_t flip) {
    std::thread up([=] {
      uint8_t buf[65536];
      uint64_t total = 0;
      for (;;) {
        ssize_t n = ::recv(c, buf, sizeof buf, 0);
        if (n <= 0) break;
        if (flip >= 0 && (int64_t)total <= flip && flip < (int64_t)(total + n)) buf[flip - total] ^= 0x10;
        if (limit && total + n >= limit) {
          const size_t part = (size_t)(limit - total);
          if (part) ::send(s, buf, part, MSG_NOSIGNAL);
          break;
        }
        total += n;
        if (::send(s, buf, n, MSG_NOSIGNAL) != n) break;
        if (int t = throttle_us.load()) usleep(t);
      }
      ::shutdown(c, SHUT_RDWR);
      ::shutdown(s, SHUT_RDWR);
    });
    std::thread down([=] {
      uint8_t buf[65536];
      for (;;) {
        ssize_t n = ::recv(s, buf, sizeof buf, 0);
        if (n <= 0) break;
        if (::send(c, buf, n, MSG_NOSIGNAL) != n) break;
      }
      ::shutdown(c, SHUT_RDWR);
      ::shutdown(s, SHUT_RDWR);
    });
    up.join();
    down.join();
    ::close(c);
    ::close(s);
  }
  void shutdown_all() {
    stop = true;
    if (th.joinable()) th.join();
    for (auto& t : mgr) t.join();
    if (lfd >= 0) ::close(lfd);
  }
};

// ---------------------------------------------------------------- helpers
static std::string make_dir() {
  char t[] = "/tmp/s64test.XXXXXX";
  return mkdtemp(t);
}

static void make_file(const std::string& path, size_t n, uint32_t seed) {
  std::ofstream f(path, std::ios::binary);
  std::vector<uint8_t> b(1 << 16);
  uint32_t x = seed * 2654435761u + 1;
  size_t left = n;
  while (left) {
    const size_t k = std::min(left, b.size());
    for (size_t i = 0; i < k; ++i) { x ^= x << 13; x ^= x >> 17; x ^= x << 5; b[i] = (uint8_t)x; }
    f.write((const char*)b.data(), k);
    left -= k;
  }
}

static bool files_equal(const std::string& a, const std::string& b) {
  std::ifstream fa(a, std::ios::binary), fb(b, std::ios::binary);
  if (!fa || !fb) return false;
  std::vector<char> x(1 << 20), y(1 << 20);
  for (;;) {
    fa.read(x.data(), x.size());
    fb.read(y.data(), y.size());
    if (fa.gcount() != fb.gcount()) return false;
    if (fa.gcount() == 0) return true;
    if (std::memcmp(x.data(), y.data(), (size_t)fa.gcount()) != 0) return false;
  }
}

static std::string tree_root(const std::string& path, size_t chunk) {
  std::ifstream f(path, std::ios::binary);
  std::vector<char> b(chunk);
  Sha256 root;
  for (;;) {
    f.read(b.data(), b.size());
    const size_t n = (size_t)f.gcount();
    if (n == 0) break;
    uint8_t h[32];
    Sha256::hash(b.data(), n, h);
    root.update(h, 32);
  }
  uint8_t out[32];
  root.finish(out);
  return hex(out, 32);
}

static Config test_cfg(const char* dev, bool auto_accept) {
  Config c;
  c.device_name = dev;
  c.auto_accept = auto_accept;
  c.io_timeout_ms = 4000;
  c.connect_timeout_ms = 2000;
  c.done_timeout_ms = 10000;
  c.offer_timeout_ms = 5000;
  c.retry_base_ms = 100;
  c.retry_max_ms = 400;
  c.progress_interval_ms = 50;
  return c;
}

struct Rig {
  std::string rxdir = make_dir(), srcdir = make_dir();
  Sink rs, ss;
  std::unique_ptr<Engine> rx, tx;
  uint16_t port = 0;
  Rig(bool auto_accept = true, Config tcfg = test_cfg("sender", true)) {
    rx.reset(new Engine(test_cfg("receiver", auto_accept), &rs));
    tx.reset(new Engine(tcfg, &ss));
    Err e = rx->start_receiver(rxdir, 0, &port);
    CHECK(e == Err::Ok, "start_receiver -> %s", err_name(e));
  }
};

// ---------------------------------------------------------------- tests
static void test_sha() {
  std::printf("[sha256] hardware=%d\n", Sha256::hardware_accelerated());
  uint8_t h[32];
  Sha256::hash("abc", 3, h);
  CHECK(hex(h, 32) == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", "abc vector");
  const char* two = "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq";
  Sha256::hash(two, std::strlen(two), h);
  CHECK(hex(h, 32) == "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1", "two-block vector");
  Sha256::hash("", 0, h);
  CHECK(hex(h, 32) == "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", "empty vector");
  std::vector<uint8_t> big(3 * 1024 * 1024 + 17);
  uint32_t x = 12345;
  for (auto& b : big) { x = x * 1664525u + 1013904223u; b = (uint8_t)(x >> 24); }
  uint8_t a[32], b2[32];
  for (size_t len : {size_t(0), size_t(1), size_t(55), size_t(56), size_t(63), size_t(64), size_t(65), size_t(119),
                     size_t(120), size_t(1000), big.size()}) {
    Sha256::hash(big.data(), len, a);
    Sha256::hash_software(big.data(), len, b2);
    CHECK(std::memcmp(a, b2, 32) == 0, "hw/sw mismatch len=%zu", len);
    Sha256 inc;  // incremental in odd pieces
    for (size_t o = 0; o < len;) { size_t k = std::min<size_t>(len - o, 37 + o % 91); inc.update(big.data() + o, k); o += k; }
    inc.finish(b2);
    CHECK(std::memcmp(a, b2, 32) == 0, "incremental mismatch len=%zu", len);
  }
}

static void test_basic_sizes() {
  std::printf("[basic] sizes around chunk boundaries, hostile names\n");
  Rig r;
  const size_t C = kDefaultChunkSize;
  struct Case { size_t size; const char* name; } cases[] = {
      {0, "empty.bin"}, {1, "one.bin"}, {C, "exact.bin"}, {C + 1, "plus1.bin"}, {5 * C - 3, "big.bin"},
      {1000, "../../evil.bin"}, {777, "emoji \xF0\x9F\x98\x80.txt"}};
  int i = 0;
  for (auto& c : cases) {
    const std::string src = r.srcdir + "/src" + std::to_string(i);
    make_file(src, c.size, 100 + i);
    Sink& ss = r.ss;
    const size_t before = ss.count(EventKind::Completed);
    uint64_t id = r.tx->send_file("127.0.0.1", r.port, src, c.name, "peerA");
    CHECK(id != 0, "send_file returned 0");
    Event ce;
    bool ok = false;
    for (int t = 0; t < 200 && !ok; ++t) {
      std::this_thread::sleep_for(std::chrono::milliseconds(50));
      ok = ss.count(EventKind::Completed) > before;
    }
    CHECK(ok, "sender did not complete size=%zu", c.size);
    ++i;
  }
  // collect receiver completions and verify content + root hash
  std::this_thread::sleep_for(std::chrono::milliseconds(300));
  std::lock_guard<std::mutex> g(r.rs.m);
  int done = 0;
  for (auto& e : r.rs.ev) {
    if (e.kind != EventKind::Completed) continue;
    ++done;
    CHECK(e.name.find("..") == std::string::npos, "path traversal not stripped: %s", e.name.c_str());
    CHECK(e.name.rfind(r.rxdir, 0) == 0, "saved outside rx dir: %s", e.name.c_str());
  }
  CHECK(done == 7, "receiver completions = %d", done);
  for (int k = 0; k < 7; ++k) {
    const std::string src = r.srcdir + "/src" + std::to_string(k);
    bool found = false;
    for (auto& e : r.rs.ev) {
      if (e.kind == EventKind::Completed && e.total == cases[k].size && files_equal(src, e.name)) {
        if (cases[k].size) CHECK(e.message == tree_root(src, C), "root hash mismatch for case %d", k);
        found = true;
        break;
      }
    }
    CHECK(found, "no identical saved file for case %d (size %zu)", k, cases[k].size);
  }
}

static void test_faults() {
  std::printf("[faults] connection kills + bit flip, 37.5 MB, resume must be seamless\n");
  Rig r;
  Proxy px;
  px.kill_after = {9u * 1024 * 1024 + 12345, 14u * 1024 * 1024, 0};
  px.start(r.port);
  const std::string src = r.srcdir + "/fault.bin";
  make_file(src, 37 * 1024 * 1024 + 512 * 1024, 7);
  uint64_t id = r.tx->send_file("127.0.0.1", px.port, src, "fault.bin", "peerB");
  CHECK(id != 0, "id");
  Event ce;
  CHECK(r.ss.wait(EventKind::Completed, 60000, &ce), "sender never completed");
  CHECK(r.ss.count(EventKind::Retrying) >= 2, "expected >=2 retries, got %zu", r.ss.count(EventKind::Retrying));
  CHECK(r.ss.has_started_with_progress(), "resume did not start past offset 0");
  Event rc;
  CHECK(r.rs.wait(EventKind::Completed, 10000, &rc), "receiver never completed");
  CHECK(files_equal(src, rc.name), "FILE CONTENT DIFFERS after resume");
  CHECK(rc.message == tree_root(src, kDefaultChunkSize), "receiver root hash wrong");
  CHECK(ce.message == rc.message, "sender/receiver root mismatch");
  CHECK(r.rs.count(EventKind::Interrupted) >= 2, "receiver should report interruptions");
  px.shutdown_all();

  std::printf("[faults] corrupted byte on the wire -> HashMismatch -> retry -> correct file\n");
  Rig r2;
  Proxy p2;
  p2.flip_offset = 3u * 1024 * 1024 + 4242;  // inside chunk 1 of connection 0
  p2.start(r2.port);
  const std::string s2 = r2.srcdir + "/flip.bin";
  make_file(s2, 9 * 1024 * 1024, 9);
  r2.tx->send_file("127.0.0.1", p2.port, s2, "flip.bin", "peerC");
  CHECK(r2.ss.wait(EventKind::Completed, 30000), "sender never completed (flip)");
  Event rc2;
  CHECK(r2.rs.wait(EventKind::Completed, 10000, &rc2), "receiver never completed (flip)");
  CHECK(files_equal(s2, rc2.name), "FILE CONTENT DIFFERS after corruption retry");
  CHECK(r2.rs.has_err(EventKind::Interrupted, Err::HashMismatch), "receiver did not flag HashMismatch");
  p2.shutdown_all();
}

static void test_restart_resume() {
  std::printf("[resume] sender app killed mid-transfer, new engine resumes from receiver state\n");
  Rig r;
  Proxy px;
  px.throttle_us = 1500;  // slow the wire so we can interrupt in the middle
  px.start(r.port);
  const std::string src = r.srcdir + "/restart.bin";
  make_file(src, 24 * 1024 * 1024, 21);
  r.tx->send_file("127.0.0.1", px.port, src, "restart.bin", "peerD");
  CHECK(r.ss.wait_pred(30000, [](const Event& e) { return e.kind == EventKind::Progress && e.verified >= 6u * 1024 * 1024; }),
        "never reached 6 MB verified");
  r.tx.reset();  // "process death"
  CHECK(r.rs.wait(EventKind::Interrupted, 10000), "receiver did not notice the drop");
  px.throttle_us = 0;
  Sink ss2;
  Engine tx2(test_cfg("sender2", true), &ss2);
  tx2.send_file("127.0.0.1", px.port, src, "restart.bin", "peerD");
  Event ce;
  CHECK(ss2.wait(EventKind::Completed, 40000, &ce), "second sender did not complete");
  CHECK(ss2.has_started_with_progress(), "new engine restarted from zero instead of resuming");
  Event rc;
  CHECK(r.rs.wait(EventKind::Completed, 10000, &rc), "receiver never completed");
  CHECK(files_equal(src, rc.name), "FILE CONTENT DIFFERS after restart-resume");
  px.shutdown_all();
}

static void test_user_decisions() {
  std::printf("[decisions] manual accept, decline, receiver-side cancel\n");
  Rig r(false);
  const std::string src = r.srcdir + "/m.bin";
  make_file(src, 3 * 1024 * 1024, 3);

  uint64_t id = r.tx->send_file("127.0.0.1", r.port, src, "m.bin", "peerE");
  Event offer;
  CHECK(r.rs.wait(EventKind::IncomingOffer, 5000, &offer), "no IncomingOffer event");
  CHECK(offer.message == "sender", "sender device name = '%s'", offer.message.c_str());
  CHECK(offer.transfer_id == id, "offer id mismatch");
  r.rx->respond(id, true);
  Event rc;
  CHECK(r.ss.wait(EventKind::Completed, 15000), "accepted transfer did not complete");
  CHECK(r.rs.wait(EventKind::Completed, 5000, &rc) && files_equal(src, rc.name), "accepted file differs");

  const std::string src2 = r.srcdir + "/d.bin";
  make_file(src2, 1024 * 1024, 4);
  Rig r2(false);
  uint64_t id2 = r2.tx->send_file("127.0.0.1", r2.port, src2, "d.bin", "peerF");
  CHECK(r2.rs.wait(EventKind::IncomingOffer, 5000), "no offer (decline test)");
  r2.rx->respond(id2, false);
  Event fe;
  CHECK(r2.ss.wait(EventKind::Failed, 10000, &fe), "decline did not fail the sender");
  CHECK(fe.err == Err::Rejected, "expected Rejected, got %s", err_name(fe.err));
  CHECK(r2.ss.count(EventKind::Retrying) == 0, "a decline must not be retried");

  Rig r3(true);
  Proxy px;
  px.throttle_us = 2000;
  px.start(r3.port);
  const std::string src3 = r3.srcdir + "/c.bin";
  make_file(src3, 30 * 1024 * 1024, 5);
  uint64_t id3 = r3.tx->send_file("127.0.0.1", px.port, src3, "c.bin", "peerG");
  CHECK(r3.rs.wait_pred(20000, [](const Event& e) { return e.kind == EventKind::Progress && e.done > 2u * 1024 * 1024; }),
        "no progress before cancel");
  r3.rx->cancel(id3);
  CHECK(r3.rs.wait(EventKind::Cancelled, 10000), "receiver did not report Cancelled");
  CHECK(r3.ss.wait_pred(20000, [](const Event& e) { return e.kind == EventKind::Cancelled || e.kind == EventKind::Failed; }),
        "sender did not stop after receiver cancel");
  CHECK(r3.ss.count(EventKind::Completed) == 0, "cancelled transfer must not complete");
  px.shutdown_all();
}

static void test_small_chunks_many_slots() {
  std::printf("[config] 64 KB chunks, 8 slots, 4 workers, throughput\n");
  Config t = test_cfg("sender", true);
  t.chunk_size = 64 * 1024;
  t.slots = 8;
  t.workers = 4;
  Rig r(true, t);
  const std::string src = r.srcdir + "/s.bin";
  make_file(src, 64 * 1024 * 1024 + 999, 11);
  auto t0 = std::chrono::steady_clock::now();
  r.tx->send_file("127.0.0.1", r.port, src, "s.bin", "peerH");
  CHECK(r.ss.wait(EventKind::Completed, 60000), "no completion");
  double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
  Event rc;
  CHECK(r.rs.wait(EventKind::Completed, 5000, &rc) && files_equal(src, rc.name), "content differs");
  CHECK(rc.message == tree_root(src, 64 * 1024), "root hash wrong");
  std::printf("  64 MB in %.2fs = %.0f MB/s (loopback, includes SHA-256 both sides)\n", secs, 64.0 / secs);
}


// ---------------------------------------------------------------- network stability
static void test_keepalive_options() {
  std::printf("[heartbeat] TCP keep-alive options are applied from the config\n");
  Err e = Err::Ok;
  uint16_t port = 0;
  const int lfd = net::listen_tcp(0, &port, e);
  CHECK(lfd >= 0, "listen");
  std::atomic<bool> never{false};
  const int cfd = net::connect_tcp("127.0.0.1", port, 2000, never, e);
  CHECK(cfd >= 0, "connect");
  net::tune(cfd, 4000, 3, 1, 3);
  auto geti = [&](int level, int opt) {
    int v = -1;
    socklen_t l = sizeof v;
    getsockopt(cfd, level, opt, &v, &l);
    return v;
  };
  CHECK(geti(SOL_SOCKET, SO_KEEPALIVE) == 1, "SO_KEEPALIVE");
  CHECK(geti(IPPROTO_TCP, TCP_KEEPIDLE) == 3, "idle=%d", geti(IPPROTO_TCP, TCP_KEEPIDLE));
  CHECK(geti(IPPROTO_TCP, TCP_KEEPINTVL) == 1, "intvl=%d", geti(IPPROTO_TCP, TCP_KEEPINTVL));
  CHECK(geti(IPPROTO_TCP, TCP_KEEPCNT) == 3, "cnt=%d", geti(IPPROTO_TCP, TCP_KEEPCNT));
  CHECK(geti(IPPROTO_TCP, TCP_USER_TIMEOUT) == 4000, "user timeout=%d", geti(IPPROTO_TCP, TCP_USER_TIMEOUT));
  net::tune(cfd, 60000, 3, 1, 3);  // a long I/O timeout never lets a dead path linger more than 10 s
  CHECK(geti(IPPROTO_TCP, TCP_USER_TIMEOUT) == 10000, "user timeout cap=%d", geti(IPPROTO_TCP, TCP_USER_TIMEOUT));
  ::close(cfd);
  ::close(lfd);
}

static void test_network_drop_resumes() {
  std::printf("[network] connectivity lost mid-transfer -> instant drop, reconnect, resume from last verified chunk\n");
  Rig r;
  Proxy px;
  px.throttle_us = 1500;
  px.start(r.port);
  const std::string src = r.srcdir + "/netdrop.bin";
  make_file(src, 24 * 1024 * 1024, 33);
  r.tx->send_file("127.0.0.1", px.port, src, "netdrop.bin", "peerN");
  CHECK(r.ss.wait_pred(30000, [](const Event& e) { return e.kind == EventKind::Progress && e.verified >= 4u * 1024 * 1024; }),
        "never reached 4 MB verified");
  px.throttle_us = 0;
  const auto t0 = std::chrono::steady_clock::now();
  r.tx->network_changed(true, true);  // both phones report that their link address vanished
  r.rx->network_changed(true, true);
  Event re;
  CHECK(r.ss.wait(EventKind::Retrying, 3000, &re), "sender was not told promptly");
  const auto dt = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
  CHECK(dt < 1500, "drop took %lld ms (keep-alive would need >= 6 s)", static_cast<long long>(dt));
  CHECK(re.message == "network lost", "retry reason '%s'", re.message.c_str());
  Event ie;
  CHECK(r.rs.wait(EventKind::Interrupted, 3000, &ie), "receiver was not told");
  CHECK(ie.message == "network lost", "interrupt reason '%s'", ie.message.c_str());
  Event ce;
  CHECK(r.ss.wait(EventKind::Completed, 40000, &ce), "sender did not complete after the drop");
  CHECK(r.ss.has_started_with_progress(), "restarted from zero instead of resuming");
  Event rc;
  CHECK(r.rs.wait(EventKind::Completed, 10000, &rc), "receiver never completed");
  CHECK(files_equal(src, rc.name), "FILE CONTENT DIFFERS after network drop");
  px.shutdown_all();
}

static void test_offline_patience() {
  std::printf("[network] offline: sender waits without burning retries, reconnects the moment the net is back\n");
  Config tcfg = test_cfg("sender", true);
  tcfg.max_retries = 2;      // normally gives up after ~3 attempts
  tcfg.retry_max_ms = 100;
  tcfg.offline_patience_ms = 60000;

  // control: same settings, network never reported down -> the job fails fast
  {
    Rig c(true, tcfg);
    c.rx->stop_receiver();
    const std::string src = c.srcdir + "/ctl.bin";
    make_file(src, 300 * 1024, 5);
    c.tx->send_file("127.0.0.1", c.port, src, "ctl.bin", "peerCtl");
    CHECK(c.ss.wait(EventKind::Failed, 8000), "control: expected the job to give up");
  }

  Rig r(true, tcfg);
  r.rx->stop_receiver();  // the other phone's hotspot is off
  r.tx->network_changed(false, true);
  const std::string src = r.srcdir + "/offline.bin";
  make_file(src, 5 * 1024 * 1024, 6);
  r.tx->send_file("127.0.0.1", r.port, src, "offline.bin", "peerO");
  std::this_thread::sleep_for(std::chrono::milliseconds(2500));  // far beyond the 3 normal attempts
  CHECK(r.ss.count(EventKind::Failed) == 0, "gave up while the network was down");
  CHECK(r.ss.count(EventKind::Retrying) >= 1, "UI never saw a reconnecting state");
  uint16_t p2 = 0;
  CHECK(r.rx->start_receiver(r.rxdir, r.port, &p2) == Err::Ok, "restart receiver on the same port");
  r.tx->network_changed(true, false);  // Wi-Fi is back
  Event ce;
  CHECK(r.ss.wait(EventKind::Completed, 15000, &ce), "no completion after the network came back");
  Event rc;
  CHECK(r.rs.wait(EventKind::Completed, 10000, &rc), "receiver never completed");
  CHECK(files_equal(src, rc.name), "FILE CONTENT DIFFERS after offline wait");
}

static void test_offline_patience_expires() {
  std::printf("[network] offline for longer than the patience window -> clean terminal failure\n");
  Config tcfg = test_cfg("sender", true);
  tcfg.offline_patience_ms = 800;
  Rig r(true, tcfg);
  r.rx->stop_receiver();
  r.tx->network_changed(false, true);
  const std::string src = r.srcdir + "/gone.bin";
  make_file(src, 200 * 1024, 8);
  r.tx->send_file("127.0.0.1", r.port, src, "gone.bin", "peerG");
  Event fe;
  CHECK(r.ss.wait(EventKind::Failed, 8000, &fe), "patience never expired");
  CHECK(fe.err == Err::Timeout, "err=%s", err_name(fe.err));
}

static void test_peer_address_update() {
  std::printf("[network] peer came back on a new address -> running send switches to it immediately\n");
  Config tcfg = test_cfg("sender", true);
  tcfg.retry_base_ms = 3000;  // a long back-off: only the address update can make this fast
  tcfg.retry_max_ms = 3000;
  Rig r(true, tcfg);
  // an address where nothing listens
  Err e = Err::Ok;
  uint16_t dead = 0;
  const int lfd = net::listen_tcp(0, &dead, e);
  ::close(lfd);
  const std::string src = r.srcdir + "/moved.bin";
  make_file(src, 6 * 1024 * 1024, 9);
  r.tx->send_file("127.0.0.1", dead, src, "moved.bin", "peerMoved");
  CHECK(r.ss.wait(EventKind::Retrying, 5000), "no retry against the dead address");
  const auto t0 = std::chrono::steady_clock::now();
  CHECK(r.tx->update_peer_address("peerMoved", "127.0.0.1", r.port) == 1, "update_peer_address count");
  CHECK(r.tx->update_peer_address("someoneElse", "127.0.0.1", r.port) == 0, "unrelated peer must not match");
  Event ce;
  CHECK(r.ss.wait(EventKind::Completed, 15000, &ce), "did not complete at the new address");
  const auto dt = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - t0).count();
  CHECK(dt < 2500, "took %lld ms (the 3 s back-off was not skipped)", static_cast<long long>(dt));
  Event rc;
  CHECK(r.rs.wait(EventKind::Completed, 10000, &rc), "receiver never completed");
  CHECK(files_equal(src, rc.name), "FILE CONTENT DIFFERS after address switch");
}

static void test_peer_seen_event() {
  std::printf("[discovery] a finished handshake is reported (name = IPv4, message = device name, peer id)\n");
  Rig r;
  crypto::Identity scanner;
  CHECK(crypto::identity_generate(scanner), "identity");
  Err e = Err::Ok;
  std::atomic<bool> never{false};
  const int fd = net::connect_tcp("127.0.0.1", r.port, 2000, never, e);
  CHECK(fd >= 0, "connect");
  HandshakeOpts o;
  o.self = &scanner;
  o.device_name = "Scanner Phone";
  PeerAuth peer;
  std::unique_ptr<SecureChannel> ch;
  CHECK(handshake_initiator(fd, o, peer, false, never, &ch) == Err::Ok, "handshake");
  Event ev;
  CHECK(r.rs.wait(EventKind::PeerSeen, 3000, &ev), "no PeerSeen event");
  CHECK(ev.name == "127.0.0.1", "ip '%s'", ev.name.c_str());
  CHECK(ev.message == "Scanner Phone", "device '%s'", ev.message.c_str());
  CHECK(ev.peer_id == crypto::id_hex(scanner.id), "peer id '%s'", ev.peer_id.c_str());
  CHECK(!ev.trusted, "an unpaired device must not be reported as trusted");
  CHECK(ev.transfer_id == 0, "must not look like a transfer");
  CHECK(r.rs.count(EventKind::Paired) == 0, "no pairing proof was sent");
  ::close(fd);
}

// ---------------------------------------------------------------- security
static void put_le32_test(uint8_t* p, uint32_t v) {
  for (int i = 0; i < 4; ++i) p[i] = uint8_t(v >> (8 * i));
}
static std::string hexs(const uint8_t* d, size_t n) { return hex(d, n); }

static void test_known_answers() {
  std::printf("[crypto] known answers (computed independently with Python hashlib/hmac + libsodium)\n");
  uint8_t key[64], msg[100];
  for (int i = 0; i < 64; ++i) key[i] = uint8_t(i * 3 + 1);
  for (int i = 0; i < 100; ++i) msg[i] = uint8_t(i * 7 + 5);
  uint8_t out[64], o1[64], o2[64];
  detail::hmac_blake2b(out, key, msg, 100);
  CHECK(hexs(out, 64) == "56c1fb47e3a8e84ba7b1bf43be30cc32f85b5466749513f265fa0a5c7ff0675be75407cc60294b77ecdcd6b17c033fb5947c79f3b32b5f954ac769c43b41e2d2", "HMAC-BLAKE2b");
  detail::hmac_blake2b(out, key, nullptr, 0);
  CHECK(hexs(out, 64) == "551b6b8a6ced5d38f38df0d9c476d53dfdaddace95d24bfc79bf3e34e45b7d99d05e2c57c43a28552d1068f12f1fb3662f602e9fd45222fad5831368560215c0", "HMAC-BLAKE2b, empty message");
  detail::hkdf2(key, msg, 32, o1, o2);
  CHECK(hexs(o1, 64) == "1139c347d9e2a1955a35141dc33cd19e1bd844437b495c9b37257cc6db39f0804885956ba4a1454a71e7fcb999801e33df8d9567996666fbddea901f8aefaad2", "HKDF output 1");
  CHECK(hexs(o2, 64) == "aa4a1149c67399b5f281fcaf327ea325903179e819b71d53a9ea2bd5c809afaa23111d3ca0b615fdbacb5b288049db44416773e5c39c05095e7f352fa6b85d0d", "HKDF output 2");
  uint8_t pub[32];
  for (int i = 0; i < 32; ++i) pub[i] = uint8_t(i + 1);
  uint8_t id[16];
  crypto::derive_id(pub, id);
  CHECK(hexs(id, 16) == "2a94ad72e2fe2bb68552dbdc7df60506", "device id");
  uint8_t secret[16], h[64], proof[32];
  for (int i = 0; i < 16; ++i) secret[i] = uint8_t(i + 100);
  for (int i = 0; i < 64; ++i) h[i] = uint8_t(i * 5);
  detail::pairing_proof(proof, secret, 16, h);
  CHECK(hexs(proof, 32) == "2acb2431eabeaa351b2daae63125a3e4f7ed11453b17c0093c997ce40d565582", "pairing proof");
}

static void test_crypto_vectors() {
  std::printf("[crypto] X25519 / identity / ids\n");
  // RFC 7748 section 6.1 Diffie-Hellman test
  const uint8_t a_priv[32] = {0x77,0x07,0x6d,0x0a,0x73,0x18,0xa5,0x7d,0x3c,0x16,0xc1,0x72,0x51,0xb2,0x66,0x45,
                              0xdf,0x4c,0x2f,0x87,0xeb,0xc0,0x99,0x2a,0xb1,0x77,0xfb,0xa5,0x1d,0xb9,0x2c,0x2a};
  const uint8_t b_priv[32] = {0x5d,0xab,0x08,0x7e,0x62,0x4a,0x8a,0x4b,0x79,0xe1,0x7f,0x8b,0x83,0x80,0x0e,0xe6,
                              0x6f,0x3b,0xb1,0x29,0x26,0x18,0xb6,0xfd,0x1c,0x2f,0x8b,0x27,0xff,0x88,0xe0,0xeb};
  uint8_t a_pub[32], b_pub[32], k1[32], k2[32];
  crypto_x25519_public_key(a_pub, a_priv);
  crypto_x25519_public_key(b_pub, b_priv);
  CHECK(hexs(a_pub, 32) == "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", "alice public");
  CHECK(hexs(b_pub, 32) == "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", "bob public");
  crypto_x25519(k1, a_priv, b_pub);
  crypto_x25519(k2, b_priv, a_pub);
  CHECK(hexs(k1, 32) == "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742", "shared secret");
  CHECK(std::memcmp(k1, k2, 32) == 0, "both sides agree");

  crypto::Identity id;
  crypto::identity_from_private(id, a_priv);
  CHECK(std::memcmp(id.pub, a_pub, 32) == 0, "identity public key");
  CHECK(crypto::id_hex(id.id).size() == 32, "id is 32 hex chars");
  uint8_t back[16];
  CHECK(crypto::id_from_hex(crypto::id_hex(id.id), back) && std::memcmp(back, id.id, 16) == 0, "id hex round trip");
  CHECK(!crypto::id_from_hex("zz" + crypto::id_hex(id.id).substr(2), back), "non-hex rejected");
  CHECK(!crypto::id_from_hex("abcd", back), "short id rejected");
  crypto::Identity other;
  crypto::identity_generate(other);
  CHECK(std::memcmp(other.id, id.id, 16) != 0, "different keys, different ids");
}

// Runs a full handshake over a socketpair-like loopback and returns both channels.
struct Link {
  int lfd = -1, cfd = -1, sfd = -1;
  Link() {
    uint16_t port = 0;
    Err e = Err::Ok;
    lfd = net::listen_tcp(0, &port, e);
    std::atomic<bool> never{false};
    cfd = net::connect_tcp("127.0.0.1", port, 2000, never, e);
    sfd = net::accept_tcp(lfd, never);
    net::tune(cfd, 3000);
    net::tune(sfd, 3000);
  }
  ~Link() {
    if (cfd >= 0) ::close(cfd);
    if (sfd >= 0) ::close(sfd);
    if (lfd >= 0) ::close(lfd);
  }
};

static void test_handshake_and_channel() {
  std::printf("[secure] handshake, identities, encrypted records, tamper detection\n");
  crypto::Identity ci, si;
  crypto::identity_generate(ci);
  crypto::identity_generate(si);
  std::atomic<bool> never{false};
  Link l;
  HandshakeOpts co, so;
  co.self = &ci;
  co.device_name = "Client";
  so.self = &si;
  so.device_name = "Server";
  PeerAuth cpeer, speer;
  std::unique_ptr<SecureChannel> cch, sch;
  Err se = Err::Internal;
  bool v1 = false;
  std::thread srv([&] { se = handshake_responder(l.sfd, so, speer, never, &sch, &v1); });
  const Err ce = handshake_initiator(l.cfd, co, cpeer, false, never, &cch);
  srv.join();
  CHECK(ce == Err::Ok && se == Err::Ok, "handshake client=%s server=%s", err_name(ce), err_name(se));
  CHECK(cpeer.id_hex == crypto::id_hex(si.id) && cpeer.device == "Server", "client learned the server identity");
  CHECK(speer.id_hex == crypto::id_hex(ci.id) && speer.device == "Client", "server learned the client identity");
  CHECK(!speer.proof_ok, "no proof was sent");
  if (!cch || !sch) return;

  // both directions, odd sizes, and a write bigger than one record
  std::vector<uint8_t> msg(300000), got(300000);
  for (size_t i = 0; i < msg.size(); ++i) msg[i] = static_cast<uint8_t>(i * 7 + 3);
  std::thread rd([&] {
    CHECK(sch->recv(l.sfd, got.data(), 5, never) == Err::Ok, "recv 5");
    CHECK(sch->recv(l.sfd, got.data() + 5, got.size() - 5, never) == Err::Ok, "recv rest");
  });
  CHECK(cch->send(l.cfd, msg.data(), 5, never, true) == Err::Ok, "send 5 (more)");
  CHECK(cch->send(l.cfd, msg.data() + 5, msg.size() - 5, never, false) == Err::Ok, "send rest");
  rd.join();
  CHECK(got == msg, "payload survives the round trip");
  const uint8_t ping[3] = {1, 2, 3};
  uint8_t pong[3] = {0, 0, 0};
  CHECK(sch->send(l.sfd, ping, 3, never, false) == Err::Ok, "reply");
  CHECK(cch->recv(l.cfd, pong, 3, never) == Err::Ok && std::memcmp(ping, pong, 3) == 0, "reverse direction");

  // On the wire the data is not readable: capture raw bytes from a second pair and look for plaintext.
  {
    Link w;
    crypto::Identity a, b;
    crypto::identity_generate(a);
    crypto::identity_generate(b);
    HandshakeOpts ao, bo;
    ao.self = &a; bo.self = &b;
    PeerAuth ap, bp;
    std::unique_ptr<SecureChannel> ach, bch;
    bool bv1 = false;
    std::thread t([&] { handshake_responder(w.sfd, bo, bp, never, &bch, &bv1); });
    handshake_initiator(w.cfd, ao, ap, false, never, &ach);
    t.join();
    const char secret[] = "TOP-SECRET-PAYLOAD-0123456789";
    CHECK(ach->send(w.cfd, secret, sizeof secret, never, false) == Err::Ok, "send secret");
    uint8_t raw[256];
    const ssize_t r = ::recv(w.sfd, raw, sizeof raw, 0);  // raw bytes, bypassing the channel
    CHECK(r > static_cast<ssize_t>(sizeof secret), "record has a length prefix and a tag");
    bool leaked = false;
    for (ssize_t i = 0; i + 10 < r; ++i) if (std::memcmp(raw + i, "TOP-SECRET", 10) == 0) leaked = true;
    CHECK(!leaked, "plaintext visible on the wire!");
  }

  // Flipping any single bit of a record must be detected.
  {
    Link w;
    crypto::Identity a, b;
    crypto::identity_generate(a);
    crypto::identity_generate(b);
    HandshakeOpts ao, bo;
    ao.self = &a; bo.self = &b;
    PeerAuth ap, bp;
    std::unique_ptr<SecureChannel> ach, bch;
    bool bv1 = false;
    std::thread t([&] { handshake_responder(w.sfd, bo, bp, never, &bch, &bv1); });
    handshake_initiator(w.cfd, ao, ap, false, never, &ach);
    t.join();
    const uint8_t data[40] = {9};
    ach->send(w.cfd, data, sizeof data, never, false);
    uint8_t raw[128];
    const ssize_t n = ::recv(w.sfd, raw, sizeof raw, 0);
    int undetected = 0;
    for (ssize_t byte = 0; byte < n; ++byte) {
      // fresh pair per flip so the receiver counter state is clean
      Link x;
      crypto::Identity c, d;
      crypto::identity_generate(c);
      crypto::identity_generate(d);
      HandshakeOpts co2, do2;
      co2.self = &c; do2.self = &d;
      PeerAuth cp, dp;
      std::unique_ptr<SecureChannel> cch2, dch2;
      bool dv1 = false;
      std::thread t2([&] { handshake_responder(x.sfd, do2, dp, never, &dch2, &dv1); });
      handshake_initiator(x.cfd, co2, cp, false, never, &cch2);
      t2.join();
      cch2->send(x.cfd, data, sizeof data, never, false);
      uint8_t rec[128];
      const ssize_t m = ::recv(x.sfd, rec, sizeof rec, 0);
      rec[byte < m ? byte : 0] ^= 0x01;
      // feed the damaged record back through a loopback into the channel
      Link y;
      // re-handshake is unnecessary: decrypt with the same dch2 by writing to a pipe of our own
      int pf[2];
      if (::pipe(pf) != 0) { ++undetected; continue; }
      if (::write(pf[1], rec, static_cast<size_t>(m)) < 0) { ++undetected; ::close(pf[0]); ::close(pf[1]); continue; }
      ::close(pf[1]);
      uint8_t out[40];
      const Err re = dch2->recv(pf[0], out, sizeof out, never);
      ::close(pf[0]);
      if (re == Err::Ok) ++undetected;
    }
    CHECK(undetected == 0, "%d single-bit flips went unnoticed", undetected);
  }
}

static void test_wrong_identity_refused() {
  std::printf("[secure] a device that answers with the wrong key is refused (no impersonation)\n");
  crypto::Identity ci, real, impostor;
  crypto::identity_generate(ci);
  crypto::identity_generate(real);
  crypto::identity_generate(impostor);
  std::atomic<bool> never{false};
  Link l;
  HandshakeOpts co, so;
  co.self = &ci;
  so.self = &impostor;  // answers, but is not who the client expects
  co.expect_id = real.id;
  PeerAuth cp, sp;
  std::unique_ptr<SecureChannel> cch, sch;
  bool v1 = false;
  std::thread srv([&] { handshake_responder(l.sfd, so, sp, never, &sch, &v1); });
  const Err ce = handshake_initiator(l.cfd, co, cp, false, never, &cch);
  ::shutdown(l.cfd, SHUT_RDWR);
  srv.join();
  CHECK(ce == Err::Auth, "expected Auth, got %s", err_name(ce));
  CHECK(!cch, "no channel may exist after a failed authentication");
}

static void test_pairing_proof() {
  std::printf("[pairing] a correct code makes the scanner trusted; a wrong or missing one does not\n");
  const uint8_t secret[16] = {1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16};
  const uint8_t wrong[16] = {9,9,9,9,9,9,9,9,9,9,9,9,9,9,9,9};
  struct Case { const uint8_t* proof; bool expect; const char* what; } cases[] = {
      {secret, true, "right code"}, {wrong, false, "wrong code"}, {nullptr, false, "no code"}};
  for (const auto& c : cases) {
    crypto::Identity ci, si;
    crypto::identity_generate(ci);
    crypto::identity_generate(si);
    std::atomic<bool> never{false};
    Link l;
    HandshakeOpts co, so;
    co.self = &ci;
    co.pair_secret = c.proof;
    co.pair_secret_len = c.proof ? 16 : 0;
    so.self = &si;
    so.accept_secret.assign(secret, secret + 16);
    PeerAuth cp, sp;
    std::unique_ptr<SecureChannel> cch, sch;
    bool v1 = false;
    Err se = Err::Internal;
    std::thread srv([&] { se = handshake_responder(l.sfd, so, sp, never, &sch, &v1); });
    const Err ce = handshake_initiator(l.cfd, co, cp, false, never, &cch);
    srv.join();
    CHECK(ce == Err::Ok && se == Err::Ok, "%s: handshake must still succeed (%s/%s)", c.what, err_name(ce), err_name(se));
    CHECK(sp.proof_ok == c.expect, "%s: proof_ok=%d", c.what, sp.proof_ok);
  }
  // no code on display at all: even a "correct" proof means nothing
  crypto::Identity ci, si;
  crypto::identity_generate(ci);
  crypto::identity_generate(si);
  std::atomic<bool> never{false};
  Link l;
  HandshakeOpts co, so;
  co.self = &ci; co.pair_secret = secret; co.pair_secret_len = 16;
  so.self = &si;
  PeerAuth cp, sp;
  std::unique_ptr<SecureChannel> cch, sch;
  bool v1 = false;
  std::thread srv([&] { handshake_responder(l.sfd, so, sp, never, &sch, &v1); });
  handshake_initiator(l.cfd, co, cp, false, never, &cch);
  srv.join();
  CHECK(!sp.proof_ok, "no code on display: nobody can pair");
}

static void test_engine_pairing_and_trust() {
  std::printf("[pairing] engine: scanning the code pairs both ways; trusted senders are accepted without asking\n");
  Sink rs, ss;
  Config rc = test_cfg("receiver", false);
  rc.auto_accept_trusted = true;
  Engine rx(rc, &rs);
  Config tc = test_cfg("sender", true);
  Engine tx(tc, &ss);
  uint16_t port = 0;
  const std::string rxdir = make_dir();
  CHECK(rx.start_receiver(rxdir, 0, &port) == Err::Ok, "start");
  const std::string secret = "0123456789abcdef";  // 16 bytes
  rx.set_pairing_secret(secret);

  // the sender app scans the receiver's QR code: pair() with the secret, expecting the receiver's id
  crypto::Identity self;
  crypto::identity_generate(self);
  PeerAuth out;
  const Err pe = pair_with_peer(self.priv, "Scanner", "127.0.0.1", port, 3000, rx.device_id(),
                                reinterpret_cast<const uint8_t*>(secret.data()), secret.size(), out);
  CHECK(pe == Err::Ok, "pair -> %s", err_name(pe));
  CHECK(out.id_hex == rx.device_id(), "pair returns the receiver id");
  Event paired;
  CHECK(rs.wait(EventKind::Paired, 3000, &paired), "receiver did not report Paired");
  CHECK(paired.peer_id == crypto::id_hex(self.id) && paired.message == "Scanner", "paired event: %s / %s",
        paired.peer_id.c_str(), paired.message.c_str());

  // a probe returns the id and name without pairing or transferring anything
  PeerAuth probed;
  CHECK(probe_peer(self.priv, "Scanner", "127.0.0.1", port, 3000, rx.device_id(), probed) == Err::Ok, "probe");
  CHECK(probed.device == "receiver" && probed.id_hex == rx.device_id(), "probe result %s/%s", probed.device.c_str(), probed.id_hex.c_str());
  PeerAuth bad;
  CHECK(probe_peer(self.priv, "Scanner", "127.0.0.1", port, 3000, crypto::id_hex(self.id), bad) == Err::Auth,
        "probe with the wrong expected id must fail with Auth");

  // the paired device sends a file; the receiver is not on auto-accept, but trusts the sender
  // (the engine "tx" has its own identity, so tell the receiver to trust THAT identity)
  rx.set_trusted({tx.device_id()});
  const std::string src = make_dir() + "/trusted.bin";
  make_file(src, 300 * 1024, 11);
  const uint64_t id = tx.send_file("127.0.0.1", port, src, "trusted.bin", rx.device_id());
  CHECK(id != 0, "send");
  Event rc2;
  CHECK(rs.wait(EventKind::Completed, 10000, &rc2), "trusted sender should not need approval");
  CHECK(rs.count(EventKind::IncomingOffer) == 0, "no approval prompt for a trusted device");
  CHECK(files_equal(src, rc2.name), "content");
  {
    // even without a prompt, the receiver's Started event says who is sending and whether they are trusted
    std::lock_guard<std::mutex> g(rs.m);
    bool found = false;
    for (const auto& e : rs.ev) {
      if (e.kind == EventKind::Started && e.dir == Direction::Receive) {
        found = true;
        CHECK(e.message == "sender" && e.peer_id == tx.device_id() && e.trusted, "Started names the sender: '%s' %s trusted=%d",
              e.message.c_str(), e.peer_id.c_str(), e.trusted);
      }
    }
    CHECK(found, "receiver must emit a Started event");
  }

  // an untrusted sender still gets the prompt, flagged untrusted
  Sink rs2, ss2;
  Engine rx2(rc, &rs2), tx2(tc, &ss2);
  uint16_t port2 = 0;
  CHECK(rx2.start_receiver(make_dir(), 0, &port2) == Err::Ok, "start2");
  const uint64_t id2 = tx2.send_file("127.0.0.1", port2, src, "u.bin", "");
  CHECK(id2 != 0, "send2");
  Event offer;
  CHECK(rs2.wait(EventKind::IncomingOffer, 5000, &offer), "untrusted sender must be asked");
  CHECK(!offer.trusted && offer.peer_id == tx2.device_id(), "offer trust=%d id=%s", offer.trusted, offer.peer_id.c_str());
  rx2.respond(id2, false);
  CHECK(ss2.wait(EventKind::Failed, 8000), "declined");
}

static void test_sender_pins_receiver_identity() {
  std::printf("[secure] a sender that knows the receiver's id refuses a different device at that address\n");
  Sink rs, ss;
  Engine rx(test_cfg("receiver", true), &rs);
  Engine tx(test_cfg("sender", true), &ss);
  uint16_t port = 0;
  CHECK(rx.start_receiver(make_dir(), 0, &port) == Err::Ok, "start");
  crypto::Identity someone_else;
  crypto::identity_generate(someone_else);
  const std::string src = make_dir() + "/pin.bin";
  make_file(src, 50 * 1024, 5);
  const uint64_t id = tx.send_file("127.0.0.1", port, src, "pin.bin", crypto::id_hex(someone_else.id));
  CHECK(id != 0, "send");
  Event fe;
  CHECK(ss.wait(EventKind::Failed, 8000, &fe), "must fail");
  CHECK(fe.err == Err::Auth, "expected Auth, got %s", err_name(fe.err));
  CHECK(ss.count(EventKind::Retrying) == 0, "an identity failure must never be retried");
  CHECK(rs.count(EventKind::Completed) == 0 && rs.count(EventKind::IncomingOffer) == 0, "nothing may reach the receiver");
}

static void test_v1_peer_is_told_to_update() {
  std::printf("[compat] an old v1 sender gets a readable 'update' message instead of silence\n");
  Rig r;
  Err e = Err::Ok;
  std::atomic<bool> never{false};
  const int fd = net::connect_tcp("127.0.0.1", r.port, 2000, never, e);
  CHECK(fd >= 0, "connect");
  // A v1 hello, exactly as the old app sent it.
  proto::Writer w;
  w.u32(0);
  w.str("Old Phone");
  uint8_t head[proto::kHeaderSize];
  put_le32_test(head, kMagic);
  head[4] = 1;
  head[5] = 1;  // Hello
  head[6] = head[7] = 0;
  put_le32_test(head + 8, w.size());
  put_le32_test(head + 12, 0);
  CHECK(net::send_all(fd, head, sizeof head, never, true) == Err::Ok, "send head");
  CHECK(net::send_all(fd, w.data(), w.size(), never) == Err::Ok, "send body");
  uint8_t reply[proto::kHeaderSize];
  CHECK(net::recv_all(fd, reply, sizeof reply, never) == Err::Ok, "reply header");
  CHECK(reply[4] == 1 && reply[5] == static_cast<uint8_t>(proto::Msg::Reject), "a v1 Reject frame (v=%d type=%d)", reply[4], reply[5]);
  uint8_t body[proto::kMaxControl];
  const uint32_t len = static_cast<uint32_t>(reply[8]) | (static_cast<uint32_t>(reply[9]) << 8);
  CHECK(len > 0 && len < sizeof body, "body length %u", len);
  CHECK(net::recv_all(fd, body, len, never) == Err::Ok, "reply body");
  proto::Fault f;
  CHECK(proto::decode_fault(body, len, f) && f.msg.find("Update") != std::string::npos, "message '%s'", f.msg.c_str());
  CHECK(r.rs.count(EventKind::IncomingOffer) == 0, "nothing reaches the app");
  ::close(fd);
}

static void test_garbage_and_truncated_handshakes() {
  std::printf("[secure] garbage, truncated and replayed handshakes never produce events or crashes\n");
  Rig r;
  std::atomic<bool> never{false};
  auto connect = [&]() {
    Err e = Err::Ok;
    return net::connect_tcp("127.0.0.1", r.port, 2000, never, e);
  };
  { int fd = connect(); const uint8_t junk[64] = {0xde,0xad,0xbe,0xef}; ::send(fd, junk, sizeof junk, 0); ::close(fd); }
  { int fd = connect(); ::close(fd); }
  {  // a valid Hs1 header then nothing
    int fd = connect();
    uint8_t head[proto::kHeaderSize];
    proto::put_header(head, proto::Msg::Hs1, 32, 0);
    ::send(fd, head, sizeof head, 0);
    ::close(fd);
  }
  {  // a valid Hs1 with a low-order public key (all zero): the DH result is all-zero and must be refused
    int fd = connect();
    uint8_t buf[proto::kHeaderSize + 32] = {0};
    proto::put_header(buf, proto::Msg::Hs1, 32, 0);
    ::send(fd, buf, sizeof buf, 0);
    uint8_t reply[2048];
    ::recv(fd, reply, sizeof reply, 0);  // either closes or answers; it must not complete a handshake
    ::close(fd);
  }
  std::this_thread::sleep_for(std::chrono::milliseconds(300));
  CHECK(r.rs.count(EventKind::PeerSeen) == 0 && r.rs.count(EventKind::IncomingOffer) == 0, "no event from broken handshakes");
  // and the receiver still works afterwards
  const std::string src = make_dir() + "/ok.bin";
  make_file(src, 20 * 1024, 2);
  const uint64_t id = r.tx->send_file("127.0.0.1", r.port, src, "ok.bin", "");
  CHECK(id != 0, "send");
  CHECK(r.ss.wait(EventKind::Completed, 8000), "receiver must keep working after garbage");
}

static void test_blocked_device_is_refused() {
  std::printf("[block] a blocked device is refused with no prompt (even with auto-accept on); unblocking lets it in again\n");
  Sink rs, ss;
  Engine rx(test_cfg("receiver", true), &rs);  // auto-accept: only the block can stop a sender
  Engine tx(test_cfg("sender", true), &ss);
  uint16_t port = 0;
  CHECK(rx.start_receiver(make_dir(), 0, &port) == Err::Ok, "start");
  rx.set_blocked({tx.device_id()});
  const std::string src = make_dir() + "/blocked.bin";
  make_file(src, 100 * 1024, 3);
  const uint64_t id = tx.send_file("127.0.0.1", port, src, "blocked.bin", rx.device_id());
  CHECK(id != 0, "send");
  Event fe;
  CHECK(ss.wait(EventKind::Failed, 8000, &fe), "a blocked sender must fail");
  CHECK(fe.err == Err::Rejected, "expected Rejected, got %s", err_name(fe.err));
  CHECK(ss.count(EventKind::Retrying) == 0, "a refusal must not be retried");
  CHECK(rs.count(EventKind::IncomingOffer) == 0 && rs.count(EventKind::Started) == 0 && rs.count(EventKind::Completed) == 0,
        "nothing may reach the app");
  CHECK(rs.count(EventKind::PeerSeen) == 0, "a blocked device is not reported as seen");

  // somebody else is still welcome
  Sink ss2;
  Engine other(test_cfg("other", true), &ss2);
  const uint64_t id2 = other.send_file("127.0.0.1", port, src, "fine.bin", rx.device_id());
  CHECK(id2 != 0, "send other");
  CHECK(ss2.wait(EventKind::Completed, 10000), "an unblocked device must still be able to send");

  // unblock: the first device may send again
  rx.set_blocked({});
  const std::string src2 = make_dir() + "/again.bin";
  make_file(src2, 80 * 1024, 4);
  Sink ss3;
  Engine again(test_cfg("sender", true), &ss3);
  rx.set_blocked({again.device_id()});
  const uint64_t id3 = again.send_file("127.0.0.1", port, src2, "again.bin", rx.device_id());
  CHECK(id3 != 0, "send3");
  CHECK(ss3.wait(EventKind::Failed, 8000), "the newly blocked device is refused");
  rx.set_blocked({});
  const uint64_t id4 = again.send_file("127.0.0.1", port, src2, "again2.bin", rx.device_id());
  CHECK(id4 != 0, "send4");
  CHECK(ss3.wait(EventKind::Completed, 10000), "after unblocking, the device can send");
}

static bool wait_count(Sink& sink, EventKind k, size_t n, int ms) {
  const int64_t end = std::chrono::duration_cast<std::chrono::milliseconds>(
                          std::chrono::steady_clock::now().time_since_epoch()).count() + ms;
  while (true) {
    if (sink.count(k) >= n) return true;
    const int64_t now = std::chrono::duration_cast<std::chrono::milliseconds>(
                            std::chrono::steady_clock::now().time_since_epoch()).count();
    if (now >= end) return false;
    std::this_thread::sleep_for(std::chrono::milliseconds(10));
  }
}

static void test_folder_group() {
  std::printf("[folder] files of one folder arrive as separate transfers that carry their folder; same-named files do not collide\n");
  Sink rs, ss;
  Engine rx(test_cfg("receiver", false), &rs);  // manual accept: the group shows up in the offer events
  Engine tx(test_cfg("sender", false), &ss);
  uint16_t port = 0;
  CHECK(rx.start_receiver(make_dir(), 0, &port) == Err::Ok, "start");
  const std::string src = make_dir() + "/a.bin";
  make_file(src, 70 * 1024, 11);  // the very same file (name, size, time) goes to three places below

  GroupInfo g1;
  g1.id = 7; g1.files = 3; g1.bytes = 3 * 70 * 1024; g1.name = "Photos"; g1.rel_dir = "2024/trip";
  GroupInfo g2 = g1;
  g2.rel_dir = "2023";
  GroupInfo g3 = g1;
  g3.rel_dir = "";  // the top level of the folder
  const uint64_t i1 = tx.send_file("127.0.0.1", port, src, "a.bin", rx.device_id(), g1);
  const uint64_t i2 = tx.send_file("127.0.0.1", port, src, "a.bin", rx.device_id(), g2);
  const uint64_t i3 = tx.send_file("127.0.0.1", port, src, "a.bin", rx.device_id(), g3);
  CHECK(i1 != 0 && i2 != 0 && i3 != 0, "all three accepted for sending");
  CHECK(i1 != i2 && i2 != i3 && i1 != i3, "files with the same name in different folders must get different transfer ids");
  CHECK(wait_count(rs, EventKind::IncomingOffer, 3, 8000), "three offers");

  std::vector<std::string> groups;
  {
    std::lock_guard<std::mutex> g(rs.m);
    for (auto& e : rs.ev) if (e.kind == EventKind::IncomingOffer) groups.push_back(e.group);
  }
  const std::string us(1, '\x1f');
  const std::string total = std::to_string(3 * 70 * 1024);
  const std::string want1 = "7" + us + "3" + us + total + us + "Photos" + us + "2024/trip";
  const std::string want2 = "7" + us + "3" + us + total + us + "Photos" + us + "2023";
  const std::string want3 = "7" + us + "3" + us + total + us + "Photos" + us;
  CHECK(std::count(groups.begin(), groups.end(), want1) == 1, "offer 1 group: %s", groups.empty() ? "-" : groups[0].c_str());
  CHECK(std::count(groups.begin(), groups.end(), want2) == 1, "offer 2 group");
  CHECK(std::count(groups.begin(), groups.end(), want3) == 1, "offer 3 group (top level)");

  rx.respond(i1, true);
  rx.respond(i2, true);
  rx.respond(i3, true);
  CHECK(wait_count(ss, EventKind::Completed, 3, 15000), "all three complete on the sender");
  CHECK(wait_count(rs, EventKind::Completed, 3, 15000), "all three complete on the receiver");
  {
    std::lock_guard<std::mutex> g(rs.m);
    for (auto& e : rs.ev) if (e.kind == EventKind::Started || e.kind == EventKind::Completed) {
      CHECK(!e.group.empty(), "Started and Completed carry the group too (needed when files are accepted automatically)");
    }
  }

  // a plain file has no group
  Sink rs2, ss2;
  Engine rx2(test_cfg("receiver2", true), &rs2);
  Engine tx2(test_cfg("sender2", true), &ss2);
  uint16_t port2 = 0;
  CHECK(rx2.start_receiver(make_dir(), 0, &port2) == Err::Ok, "start2");
  CHECK(tx2.send_file("127.0.0.1", port2, src, "a.bin", rx2.device_id()) != 0, "send plain");
  CHECK(ss2.wait(EventKind::Completed, 10000), "plain completes");
  {
    std::lock_guard<std::mutex> g(rs2.m);
    for (auto& e : rs2.ev) CHECK(e.group.empty(), "a single file must not carry a group");
  }
}

static void test_folder_hostile_paths() {
  std::printf("[folder] hostile folder paths are refused before anything reaches the app\n");
  Sink rs, ss;
  Engine rx(test_cfg("receiver", true), &rs);  // auto-accept: only validation can stop them
  Engine tx(test_cfg("sender", true), &ss);
  uint16_t port = 0;
  CHECK(rx.start_receiver(make_dir(), 0, &port) == Err::Ok, "start");
  const std::string src = make_dir() + "/x.bin";
  make_file(src, 10 * 1024, 5);

  std::vector<std::string> bad = {
      "..", "../x", "a/../b", "a/..", "/abs", "a//b", "a/", "/", ".", "a/./b", "a\\b", "..\\x", "C:\\dir",
      std::string("a\0b", 3), "a\nb", std::string("a/") + std::string(1100, 'z'), "...",
  };
  std::string deep;
  for (int i = 0; i < 30; ++i) deep += (i ? "/d" : "d");
  bad.push_back(deep);
  int n = 0;
  for (const auto& rel : bad) {
    GroupInfo g;
    g.id = 100 + n; g.files = 1; g.bytes = 10 * 1024; g.name = "F"; g.rel_dir = rel;
    ++n;
    // the sender may refuse the over-long ones itself (returns 0); the others are refused by the receiver
    tx.send_file("127.0.0.1", port, src, "x.bin", rx.device_id(), g);
  }
  CHECK(wait_count(ss, EventKind::Failed, bad.size(), 20000), "every hostile path ends as a failed send");
  {
    std::lock_guard<std::mutex> g(ss.m);
    for (auto& e : ss.ev) if (e.kind == EventKind::Failed) CHECK(e.err == Err::BadName, "expected BadName, got %s", err_name(e.err));
  }
  CHECK(rs.count(EventKind::IncomingOffer) == 0 && rs.count(EventKind::Started) == 0 && rs.count(EventKind::Completed) == 0,
        "nothing from a hostile path may reach the app");

  // a bad folder name, and a folder with no files, are refused too
  GroupInfo noname; noname.id = 900; noname.files = 1; noname.bytes = 1; noname.name = "..";
  tx.send_file("127.0.0.1", port, src, "x.bin", rx.device_id(), noname);
  GroupInfo nofiles; nofiles.id = 901; nofiles.files = 0; nofiles.bytes = 1; nofiles.name = "F";
  tx.send_file("127.0.0.1", port, src, "x.bin", rx.device_id(), nofiles);
  CHECK(wait_count(ss, EventKind::Failed, bad.size() + 2, 15000), "bad folder name / empty folder refused");
  CHECK(rs.count(EventKind::Started) == 0, "still nothing started");

  // good nested paths pass (cleaned part by part)
  GroupInfo ok; ok.id = 950; ok.files = 1; ok.bytes = 10 * 1024; ok.name = "Good folder"; ok.rel_dir = "a b/c.d/e";
  CHECK(tx.send_file("127.0.0.1", port, src, "x.bin", rx.device_id(), ok) != 0, "good send");
  CHECK(ss.wait(EventKind::Completed, 10000), "a clean nested path is accepted");
}

static void test_folder_protocol_compat() {
  std::printf("[folder] offers and accepts stay readable both ways (old receivers ignore the folder fields)\n");
  using namespace proto;
  {
    Writer w;
    w.u64(5); w.u64(1000); w.u32(65536); w.u64(123); w.str("f.txt");
    Offer o;
    CHECK(decode_offer(w.data(), w.size(), o), "old-style offer decodes");
    CHECK(o.group_id == 0 && o.name == "f.txt", "no group");
  }
  {
    Writer w;
    w.u64(5); w.u64(1000); w.u32(65536); w.u64(123); w.str("f.txt");
    w.u64(9); w.u32(4); w.u64(4000); w.str("Dir"); w.str("a/b");
    Offer o;
    CHECK(decode_offer(w.data(), w.size(), o), "new-style offer decodes");
    CHECK(o.group_id == 9 && o.group_files == 4 && o.group_bytes == 4000 && o.group_name == "Dir" && o.rel_dir == "a/b", "fields");
  }
  {
    Writer w;
    w.u64(5); w.u64(1000); w.u32(65536); w.u64(123); w.str("f.txt");
    w.u64(9); w.u32(4);
    Offer o;
    CHECK(!decode_offer(w.data(), w.size(), o), "truncated trailer is rejected");
  }
  {
    Writer w;
    w.u64(5); w.u64(2);
    Accept a;
    CHECK(decode_accept(w.data(), w.size(), a) && a.caps == 0, "old accept: no capabilities");
    Writer w2;
    w2.u64(5); w2.u64(2); w2.u32(kCapFolders);
    CHECK(decode_accept(w2.data(), w2.size(), a) && (a.caps & kCapFolders), "new accept: folders");
  }
}

int main() {
  test_sha();
  test_basic_sizes();
  test_faults();
  test_restart_resume();
  test_user_decisions();
  test_small_chunks_many_slots();
  test_keepalive_options();
  test_network_drop_resumes();
  test_offline_patience();
  test_offline_patience_expires();
  test_peer_address_update();
  test_peer_seen_event();
  test_known_answers();
  test_crypto_vectors();
  test_handshake_and_channel();
  test_wrong_identity_refused();
  test_pairing_proof();
  test_engine_pairing_and_trust();
  test_sender_pins_receiver_identity();
  test_v1_peer_is_told_to_update();
  test_garbage_and_truncated_handshakes();
  test_blocked_device_is_refused();
  test_folder_protocol_compat();
  test_folder_group();
  test_folder_hostile_paths();
  std::printf(g_fail ? "\n%d CHECK(S) FAILED\n" : "\nALL PASSED\n", g_fail);
  return g_fail ? 1 : 0;
}
