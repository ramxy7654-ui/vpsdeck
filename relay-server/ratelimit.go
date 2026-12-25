package main

import (
	"net"
	"net/netip"
	"sync"
	"time"
)

type ipEntry struct {
	connTimes  []time.Time
	failTimes  []time.Time
	banUntil   time.Time
	banCount   int
	lastActive time.Time
}

// RateLimiter enforces per-IP connection throttling, brute-force failure tracking,
// temporary auto-banning with exponential backoff, and short-lived auth nonce replay protection.
type RateLimiter struct {
	mu sync.Mutex

	connRatePerMin int
	maxAuthFails   int
	failWindow     time.Duration
	banDuration    time.Duration
	maxBanDuration time.Duration
	trusted        []netip.Prefix

	entries map[string]*ipEntry
	nonces  map[string]time.Time
}

func newRateLimiter(cfg Config) (*RateLimiter, error) {
	var trusted []netip.Prefix
	for _, raw := range cfg.TrustedCIDRs {
		p, err := netip.ParsePrefix(raw)
		if err != nil {
			// Allow bare IP as /32 or /128 for convenience.
			addr, aerr := netip.ParseAddr(raw)
			if aerr != nil {
				return nil, err
			}
			bits := 128
			if addr.Is4() {
				bits = 32
			}
			p = netip.PrefixFrom(addr, bits)
		}
		trusted = append(trusted, p)
	}

	return &RateLimiter{
		connRatePerMin: cfg.ConnRatePerMin,
		maxAuthFails:   cfg.MaxAuthFails,
		failWindow:     cfg.FailWindow,
		banDuration:    cfg.BanDuration,
		maxBanDuration: cfg.MaxBanDuration,
		trusted:        trusted,
		entries:        make(map[string]*ipEntry),
		nonces:         make(map[string]time.Time),
	}, nil
}

func extractIP(addr net.Addr) string {
	if addr == nil {
		return "unknown"
	}
	host, _, err := net.SplitHostPort(addr.String())
	if err != nil {
		return addr.String()
	}
	return host
}

func (rl *RateLimiter) isTrusted(ip string) bool {
	if len(rl.trusted) == 0 {
		return false
	}
	addr, err := netip.ParseAddr(ip)
	if err != nil {
		return false
	}
	for _, p := range rl.trusted {
		if p.Contains(addr) {
			return true
		}
	}
	return false
}

// AllowConnection checks whether ip is currently banned or exceeding conn-rate-per-minute.
// Returns (allowed, reason, retryAfterSeconds).
func (rl *RateLimiter) AllowConnection(ip string) (bool, string, int) {
	if rl.isTrusted(ip) {
		return true, "", 0
	}
	now := time.Now()
	rl.mu.Lock()
	defer rl.mu.Unlock()

	e := rl.getOrCreate(ip, now)
	e.lastActive = now

	if now.Before(e.banUntil) {
		retry := int(time.Until(e.banUntil).Seconds()) + 1
		return false, "banned", retry
	}

	if rl.connRatePerMin > 0 {
		cutoff := now.Add(-time.Minute)
		e.connTimes = pruneBefore(e.connTimes, cutoff)
		if len(e.connTimes) >= rl.connRatePerMin {
			return false, "rate_limited", 10
		}
		e.connTimes = append(e.connTimes, now)
	}
	return true, "", 0
}

// RecordFailure records a failed auth/ID/PIN attempt for ip.
// Returns (bannedNow, retryAfterSeconds).
func (rl *RateLimiter) RecordFailure(ip string) (bool, int) {
	if rl.isTrusted(ip) || rl.maxAuthFails <= 0 {
		return false, 0
	}
	now := time.Now()
	rl.mu.Lock()
	defer rl.mu.Unlock()

	e := rl.getOrCreate(ip, now)
	e.lastActive = now

	if now.Before(e.banUntil) {
		return true, int(time.Until(e.banUntil).Seconds()) + 1
	}

	cutoff := now.Add(-rl.failWindow)
	e.failTimes = pruneBefore(e.failTimes, cutoff)
	e.failTimes = append(e.failTimes, now)

	if len(e.failTimes) >= rl.maxAuthFails {
		e.failTimes = e.failTimes[:0]
		dur := rl.banDuration << min(e.banCount, 4)
		if dur > rl.maxBanDuration || dur <= 0 {
			dur = rl.maxBanDuration
		}
		e.banUntil = now.Add(dur)
		e.banCount++
		return true, int(dur.Seconds())
	}
	return false, 0
}

// RecordSuccess clears the failure counter for ip after a valid authentication.
func (rl *RateLimiter) RecordSuccess(ip string) {
	rl.mu.Lock()
	defer rl.mu.Unlock()
	if e, ok := rl.entries[ip]; ok {
		e.failTimes = e.failTimes[:0]
		e.lastActive = time.Now()
	}
}

// IsBanned returns whether ip is currently banned and the remaining seconds.
func (rl *RateLimiter) IsBanned(ip string) (bool, int) {
	if rl.isTrusted(ip) {
		return false, 0
	}
	now := time.Now()
	rl.mu.Lock()
	defer rl.mu.Unlock()
	if e, ok := rl.entries[ip]; ok && now.Before(e.banUntil) {
		return true, int(time.Until(e.banUntil).Seconds()) + 1
	}
	return false, 0
}

// CheckAndRememberNonce rejects previously seen auth nonces within ttl to prevent replay attacks.
func (rl *RateLimiter) CheckAndRememberNonce(nonce string, ttl time.Duration) bool {
	now := time.Now()
	rl.mu.Lock()
	defer rl.mu.Unlock()
	if exp, exists := rl.nonces[nonce]; exists && now.Before(exp) {
		return false
	}
	// Hard memory safety guard on nonce cache.
	if len(rl.nonces) > 50_000 {
		for k, exp := range rl.nonces {
			if now.After(exp) {
				delete(rl.nonces, k)
			}
		}
	}
	rl.nonces[nonce] = now.Add(ttl)
	return true
}

// BannedCount returns the number of currently banned IP addresses.
func (rl *RateLimiter) BannedCount() int {
	now := time.Now()
	rl.mu.Lock()
	defer rl.mu.Unlock()
	n := 0
	for _, e := range rl.entries {
		if now.Before(e.banUntil) {
			n++
		}
	}
	return n
}

// Cleanup evicts stale IP entries and expired nonces to keep RAM usage strictly bounded.
func (rl *RateLimiter) Cleanup() {
	now := time.Now()
	idleCutoff := now.Add(-30 * time.Minute)
	rl.mu.Lock()
	defer rl.mu.Unlock()

	for ip, e := range rl.entries {
		if now.After(e.banUntil) && e.lastActive.Before(idleCutoff) {
			delete(rl.entries, ip)
		}
	}
	for nonce, exp := range rl.nonces {
		if now.After(exp) {
			delete(rl.nonces, nonce)
		}
	}
}

func (rl *RateLimiter) getOrCreate(ip string, now time.Time) *ipEntry {
	e, ok := rl.entries[ip]
	if !ok {
		e = &ipEntry{lastActive: now}
		rl.entries[ip] = e
	}
	return e
}

func pruneBefore(ts []time.Time, cutoff time.Time) []time.Time {
	i := 0
	for i < len(ts) && ts[i].Before(cutoff) {
		i++
	}
	if i == 0 {
		return ts
	}
	n := copy(ts, ts[i:])
	return ts[:n]
}
