#include "PosixPlatform.h"

#include <arpa/inet.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>

#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <random>
#include <thread>

namespace benchlink {

bool PosixStream::connect(const std::string& host, uint16_t port, bool tls, uint32_t timeoutMs, std::string& err) {
  stop();
  if (tls) return err = "the host build has no TLS: use ws:// (the device test tool)", false;
  addrinfo hints{}, *res = nullptr;
  hints.ai_family = AF_UNSPEC;
  hints.ai_socktype = SOCK_STREAM;
  std::string p = std::to_string(port);
  if (getaddrinfo(host.c_str(), p.c_str(), &hints, &res) != 0 || !res) return err = "cannot resolve " + host, false;
  for (addrinfo* ai = res; ai; ai = ai->ai_next) {
    int fd = socket(ai->ai_family, ai->ai_socktype, ai->ai_protocol);
    if (fd < 0) continue;
    fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
    int r = ::connect(fd, ai->ai_addr, ai->ai_addrlen);
    if (r != 0 && errno == EINPROGRESS) {
      pollfd pf{fd, POLLOUT, 0};
      if (poll(&pf, 1, (int)timeoutMs) == 1) {
        int e = 0;
        socklen_t l = sizeof e;
        getsockopt(fd, SOL_SOCKET, SO_ERROR, &e, &l);
        r = e == 0 ? 0 : -1;
      } else {
        r = -1;
      }
    }
    if (r == 0) {
      int one = 1;
      setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
      fd_ = fd;
      break;
    }
    close(fd);
  }
  freeaddrinfo(res);
  if (fd_ < 0) return err = "cannot connect to " + host + ":" + p, false;
  return true;
}

bool PosixStream::write(const uint8_t* data, size_t len) {
  while (len && fd_ >= 0) {
    ssize_t n = send(fd_, data, len, MSG_NOSIGNAL);
    if (n > 0) {
      data += n, len -= (size_t)n;
      continue;
    }
    if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
      pollfd pf{fd_, POLLOUT, 0};
      if (poll(&pf, 1, 5000) != 1) return false;
      continue;
    }
    return false;
  }
  return len == 0;
}

int PosixStream::read(uint8_t* buf, size_t len) {
  if (fd_ < 0) return -1;
  ssize_t n = recv(fd_, buf, len, 0);
  if (n > 0) return (int)n;
  if (n == 0) return -1;
  return errno == EAGAIN || errno == EWOULDBLOCK ? 0 : -1;
}

void PosixStream::stop() {
  if (fd_ >= 0) close(fd_);
  fd_ = -1;
}

static const auto kStart = std::chrono::steady_clock::now();

PosixPlatform::PosixPlatform() = default;

uint32_t PosixPlatform::millis() {
  return (uint32_t)std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now() - kStart).count();
}

uint32_t PosixPlatform::random32() {
  static std::mt19937 rng{std::random_device{}()};
  return rng();
}

void PosixPlatform::sleepMs(uint32_t ms) { std::this_thread::sleep_for(std::chrono::milliseconds(ms)); }

void PosixPlatform::log(LogLevel level, const char* msg) {
  static const char* names[] = {"debug", "info", "warning", "error"};
  if (verbose || level >= LogLevel::Warning) fprintf(stderr, "[%7.3f] %-7s %s\n", millis() / 1000.0, names[(int)level], msg);
}

}  // namespace benchlink
