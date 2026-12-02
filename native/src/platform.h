// Thin OS shim so bridge.cpp compiles on Windows (Winsock) and macOS/Linux (BSD sockets).
#pragma once

#include <chrono>
#include <cstdint>
#include <cstdlib>
#include <ctime>
#include <string>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <mmsystem.h>
#pragma comment(lib, "ws2_32.lib")
#pragma comment(lib, "winmm.lib")
#pragma comment(lib, "steam_api64.lib")
typedef int socklen_t;
typedef DWORD mc_loop_t;  // IP_MULTICAST_LOOP / TTL option type
typedef int mc_ttl_t;
static inline int NetError() { return WSAGetLastError(); }
static inline int PollOne(SOCKET s, int timeoutMs) {
    WSAPOLLFD p{};
    p.fd = s;
    p.events = POLLRDNORM;
    return WSAPoll(&p, 1, timeoutMs);
}
static inline void PlatformInit() {
    WSADATA wsa;
    WSAStartup(MAKEWORD(2, 2), &wsa);
}
static inline void SetEnv(const char *k, const char *v) { SetEnvironmentVariableA(k, v); }
static inline void TimerResolutionBegin() { timeBeginPeriod(1); }
static inline void TimerResolutionEnd() { timeEndPeriod(1); }

// Sleep(1) is NOT 1ms: Windows 11 ignores timeBeginPeriod for window-less / occluded processes and
// rounds it up to the 15.6ms tick. A high-resolution waitable timer is not subject to that.
static inline void SleepUs(int us) {
    thread_local HANDLE h =
        CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
    if (!h) {
        Sleep(us >= 1000 ? us / 1000 : 0);
        return;
    }
    LARGE_INTEGER due;
    due.QuadPart = -(LONGLONG)us * 10;  // relative, 100ns units
    if (SetWaitableTimer(h, &due, 0, nullptr, nullptr, FALSE)) WaitForSingleObject(h, INFINITE);
}
static inline void SetRecvTimeout(SOCKET s, int ms) {
    DWORD t = (DWORD)ms;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, (const char *)&t, sizeof t);
}
static inline void NoSigPipe(SOCKET) {}
#else
#include <arpa/inet.h>
#include <cerrno>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>
typedef int SOCKET;
typedef int BOOL;
#define TRUE 1
#define INVALID_SOCKET (-1)
#define SD_BOTH SHUT_RDWR
#define SD_SEND SHUT_WR
#define closesocket close
typedef unsigned char mc_loop_t;
typedef unsigned char mc_ttl_t;
static inline int NetError() { return errno; }
static inline int PollOne(SOCKET s, int timeoutMs) {
    pollfd p{};
    p.fd = s;
    p.events = POLLIN;
    return poll(&p, 1, timeoutMs);
}
static inline void PlatformInit() {}
static inline void SetEnv(const char *k, const char *v) { setenv(k, v, 1); }
static inline void TimerResolutionBegin() {}
static inline void TimerResolutionEnd() {}
static inline void SleepUs(int us) {
    timespec ts{us / 1000000, (long)(us % 1000000) * 1000};
    nanosleep(&ts, nullptr);
}
static inline void SetRecvTimeout(SOCKET s, int ms) {
    timeval tv{ms / 1000, (int)(ms % 1000) * 1000};
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
}
// a write to a socket the peer closed must return an error, not kill the JVM with SIGPIPE
static inline void NoSigPipe(SOCKET s) {
#ifdef SO_NOSIGPIPE
    int one = 1;
    setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof one);
#else
    (void)s;
#endif
}
#endif

#ifdef MSG_NOSIGNAL
#define MC_SEND_FLAGS MSG_NOSIGNAL
#else
#define MC_SEND_FLAGS 0
#endif

static inline long long ParseI64(const char *s) { return strtoll(s, nullptr, 10); }
static inline unsigned long long ParseU64(const char *s) { return strtoull(s, nullptr, 10); }

static inline std::string Timestamp() {
    using namespace std::chrono;
    auto now = system_clock::now();
    std::time_t t = system_clock::to_time_t(now);
    int ms = (int)(duration_cast<milliseconds>(now.time_since_epoch()).count() % 1000);
    std::tm tm{};
#ifdef _WIN32
    localtime_s(&tm, &t);
#else
    localtime_r(&t, &tm);
#endif
    char b[32];
    snprintf(b, sizeof b, "%02d:%02d:%02d.%03d", tm.tm_hour, tm.tm_min, tm.tm_sec, ms);
    return b;
}

// UTF-8 -> UTF-16 (for JNI NewString; avoids Modified-UTF-8 pitfalls)
static inline std::u16string Utf8To16(const std::string &s) {
    std::u16string out;
    size_t i = 0;
    while (i < s.size()) {
        unsigned char c = (unsigned char)s[i];
        uint32_t cp;
        int extra;
        if (c < 0x80) { cp = c; extra = 0; }
        else if ((c >> 5) == 6) { cp = c & 0x1f; extra = 1; }
        else if ((c >> 4) == 14) { cp = c & 0x0f; extra = 2; }
        else if ((c >> 3) == 30) { cp = c & 0x07; extra = 3; }
        else { out.push_back(0xfffd); i++; continue; }
        if (i + extra >= s.size()) { out.push_back(0xfffd); break; }  // truncated sequence
        bool bad = false;
        for (int k = 1; k <= extra; k++) {
            unsigned char cc = (unsigned char)s[i + k];
            if ((cc >> 6) != 2) { bad = true; break; }
            cp = (cp << 6) | (cc & 0x3f);
        }
        if (bad) { out.push_back(0xfffd); i++; continue; }
        i += extra + 1;
        if (cp >= 0x10000) {
            cp -= 0x10000;
            out.push_back((char16_t)(0xd800 + (cp >> 10)));
            out.push_back((char16_t)(0xdc00 + (cp & 0x3ff)));
        } else {
            out.push_back((char16_t)cp);
        }
    }
    return out;
}
