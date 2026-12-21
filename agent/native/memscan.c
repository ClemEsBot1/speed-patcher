// In-process memory scanner/editor (Cheat Engine style). Runs inside the patched game, so it
// needs no root: it reads/writes this process through /proc/self/mem.
#define _GNU_SOURCE
#include <fcntl.h>
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <sys/mman.h>
#include <sys/statvfs.h>
#include <sys/uio.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <jni.h>
#endif

enum { T_I8, T_I16, T_I32, T_I64, T_F32, T_F64, T_ALL };   // T_ALL: scan every type at once
enum { C_EXACT, C_BIGGER, C_SMALLER, C_BETWEEN, C_UNKNOWN, C_CHANGED, C_UNCHANGED, C_INC, C_DEC, C_INCBY, C_DECBY };
static const int SZ[] = {1, 2, 4, 8, 4, 8};
static const uint64_t MASK[] = {0xFFull, 0xFFFFull, 0xFFFFFFFFull, ~0ull};
// a result's type rides in bits 56..59 of its address
#define AMASK ((1ull << 56) - 1)
#define RA(r) ((r).addr & AMASK)
#define RT(r) ((int)(((r).addr >> 56) & 15))
#define PACK(a, t) ((uint64_t)(a) | ((uint64_t)(t) << 56))

typedef struct { uint64_t addr, val; } Res;
typedef struct { uint64_t lo, hi; } Reg;
typedef struct { int64_t i; double d; } V;
typedef struct { int cond, type; V a, b; double eps; } Q;

#define BUFSZ (4u << 20)
#define MAXREG 16384

static int memfd = -1, rtype = T_I32, mode;   // mode: 0 none, 1 result list, 2 snapshot on disk
static Res *res, *bak; static size_t nres, nbak;
static int64_t *bexp;                      // BigDouble scans: exponent of each result (parallel to res)
static uint8_t *buf, *buf2; static size_t cap;      // cap = result slots reserved (virtual); pages are only committed when used
static uintptr_t own_lo[2], own_hi[2];
static char snap_path[600];
static _Atomic int cancel_f, busy, truncated_f; static _Atomic uint64_t prog_done, prog_total;
static Reg regs[MAXREG];

static int inited, via_pvm, init_errno, init_step;   // via_pvm: use process_vm_readv/writev instead of /proc/self/mem

static ssize_t pvm(int w, uint64_t a, void *d, size_t n) {
  struct iovec l = {d, n}, r = {(void *)(uintptr_t)a, n};
  return w ? process_vm_writev(getpid(), &l, 1, &r, 1, 0) : process_vm_readv(getpid(), &l, 1, &r, 1, 0);
}
static ssize_t rd(uint64_t a, void *d, size_t n) { return via_pvm ? pvm(0, a, d, n) : pread64(memfd, d, n, (off64_t)a); }
static ssize_t wr(uint64_t a, const void *d, size_t n) {
  ssize_t r = via_pvm || memfd < 0 ? -1 : pwrite64(memfd, d, n, (off64_t)a);
  if (r == (ssize_t)n) return r;
  if ((r = pvm(1, a, (void *)d, n)) == (ssize_t)n) return r;
  uintptr_t pg = (uintptr_t)a & ~(uintptr_t)4095;                 // last resort: our own memory, plain store
  if (mprotect((void *)pg, (a + n - pg + 4095) & ~4095ull, PROT_READ | PROT_WRITE) != 0) return -1;
  memcpy((void *)(uintptr_t)a, d, n); return (ssize_t)n;
}

int ms_init(const char *dir) {
  if (dir) snprintf(snap_path, sizeof snap_path, "%s/sh_snapshot.bin", dir);
  else if (!snap_path[0]) snprintf(snap_path, sizeof snap_path, "/data/local/tmp/sh_snapshot.bin");
  if (inited) return 0;
  init_step = 1;
  if (!res) {
    // Reserve address space, not memory: results are only paid for as they are stored. Bigger on 64-bit.
    size_t want = sizeof(void *) == 8 ? (16ull << 30) : (192ull << 20), got_sz = 0; uint8_t *m = MAP_FAILED;
    for (; want >= (64ull << 20); want >>= 1) {
      m = mmap(0, 2 * want + 2ull * BUFSZ, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
      if (m != MAP_FAILED) { got_sz = want; break; }
    }
    if (m == MAP_FAILED) { init_errno = errno; return -1; }
    cap = got_sz / sizeof(Res);
    res = (Res *)m; bak = res + cap; buf = (uint8_t *)(bak + cap); buf2 = buf + BUFSZ;
    own_lo[0] = (uintptr_t)m; own_hi[0] = own_lo[0] + 2 * got_sz + 2ull * BUFSZ;
    void *be = mmap(0, cap * 8, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (be != MAP_FAILED) { bexp = be; own_lo[1] = (uintptr_t)be; own_hi[1] = own_lo[1] + cap * 8; }
  }
  init_step = 2;
  volatile int probe = 0x5afe; int got = 0;
  memfd = open("/proc/self/mem", O_RDWR | O_CLOEXEC);
  if (memfd < 0) memfd = open("/proc/self/mem", O_RDONLY | O_CLOEXEC);
  if (memfd >= 0 && pread64(memfd, &got, 4, (off64_t)(uintptr_t)&probe) == 4 && got == 0x5afe) via_pvm = 0;
  else {
    init_errno = errno; got = 0;
    if (pvm(0, (uintptr_t)&probe, &got, 4) == 4 && got == 0x5afe) via_pvm = 1;
    else { init_errno = errno; return -2; }                  // neither route can read our own memory
  }
  inited = 1; return 0;
}
int ms_init_errno(void) { return init_errno; }
int ms_init_step(void) { return init_step; }
void ms_force_pvm(int on) { via_pvm = on; }

// ---------- value helpers ----------
static V load(int t, const uint8_t *p) {
  V v = {0, 0};
  switch (t) {
    case T_I8: v.i = *(const int8_t *)p; break;
    case T_I16: { int16_t x; memcpy(&x, p, 2); v.i = x; break; }
    case T_I32: { int32_t x; memcpy(&x, p, 4); v.i = x; break; }
    case T_I64: memcpy(&v.i, p, 8); break;
    case T_F32: { float x; memcpy(&x, p, 4); v.d = x; break; }
    default: memcpy(&v.d, p, 8);
  }
  return v;
}
static void store(int t, V v, uint8_t *p) {
  switch (t) {
    case T_I8: *p = (uint8_t)v.i; break;
    case T_I16: { int16_t x = (int16_t)v.i; memcpy(p, &x, 2); break; }
    case T_I32: { int32_t x = (int32_t)v.i; memcpy(p, &x, 4); break; }
    case T_I64: memcpy(p, &v.i, 8); break;
    case T_F32: { float x = (float)v.d; memcpy(p, &x, 4); break; }
    default: memcpy(p, &v.d, 8);
  }
}
static int parse(int t, const char *s, V *v, double *eps) {
  if (!s || !*s) return 0;
  char *e; v->i = 0; v->d = 0;
  if (t >= T_F32) {
    v->d = strtod(s, &e);
    if (e == s) return 0;
    if (eps) { int dec = 0; const char *dot = strchr(s, '.'); if (dot) for (dot++; *dot >= '0' && *dot <= '9'; dot++) dec++; *eps = 0.5 * pow(10, -dec); }
  } else {
    int hex = (s[0] == '0' && (s[1] == 'x' || s[1] == 'X')) || ((s[0] == '-' || s[0] == '+') && s[1] == '0' && (s[2] == 'x' || s[2] == 'X'));
    if (!hex && strpbrk(s, ".eE")) return 0;                         // fractional text can't be an integer
    v->i = strtoll(s, &e, 0); if (e == s) return 0;
    static const long long LO[] = {-128, -32768, -2147483648LL}, HI[] = {255, 65535, 4294967295LL};
    if (t < T_I64 && (v->i < LO[t] || v->i > HI[t])) return 0;       // doesn't fit this width
  }
  return 1;
}
static void fmt(int t, const uint8_t *p, char *o, size_t n) {
  V v = load(t, p);
  if (t == T_F32) snprintf(o, n, "%.6g", v.d); else if (t == T_F64) snprintf(o, n, "%.10g", v.d); else snprintf(o, n, "%lld", (long long)v.i);
}

static int test(const Q *q, V cur, V prev) {
  int fl = q->type >= T_F32; const V *a = &q->a, *b = &q->b;
  if (fl) {
    double c = cur.d, p = prev.d, e = q->eps; if (c != c) return 0;
    switch (q->cond) {
      case C_EXACT: return fabs(c - a->d) < e;
      case C_BIGGER: return c > a->d; case C_SMALLER: return c < a->d;
      case C_BETWEEN: return c >= a->d && c <= b->d;
      case C_CHANGED: return fabs(c - p) > 1e-9 * (fabs(p) + 1); case C_UNCHANGED: return fabs(c - p) <= 1e-9 * (fabs(p) + 1);
      case C_INC: return c > p; case C_DEC: return c < p;
      case C_INCBY: return fabs(c - p - a->d) < e; case C_DECBY: return fabs(p - c - a->d) < e;
    }
  } else {
    int64_t c = cur.i, p = prev.i;
    switch (q->cond) {
      case C_EXACT: return ((c ^ a->i) & MASK[q->type]) == 0; case C_BIGGER: return c > a->i; case C_SMALLER: return c < a->i;
      case C_BETWEEN: return c >= a->i && c <= b->i;
      case C_CHANGED: return c != p; case C_UNCHANGED: return c == p; case C_INC: return c > p; case C_DEC: return c < p;
      case C_INCBY: return c - p == a->i; case C_DECBY: return p - c == a->i;
    }
  }
  return 0;
}

// ---------- regions ----------
static size_t list_regions(void) {
  FILE *f = fopen("/proc/self/maps", "r"); if (!f) return 0;
  char l[600]; size_t n = 0;
  while (fgets(l, sizeof l, f) && n < MAXREG) {
    unsigned long lo, hi; char pr[8], path[400] = "";
    if (sscanf(l, "%lx-%lx %7s %*s %*s %*s %399[^\n]", &lo, &hi, pr, path) < 3) continue;
    if (pr[0] != 'r' || pr[1] != 'w') continue;
    const char *p = path; while (*p == ' ') p++;
    if (!strncmp(p, "[vvar", 5) || !strncmp(p, "[vsys", 5) || strstr(p, "dmabuf") || strstr(p, "/memfd:jit") || strstr(p, "/memfd:doublemapper")) continue;
    if (!strncmp(p, "/dev/", 5) && strncmp(p, "/dev/ashmem", 11)) continue;       // gpu / driver buffers; ashmem holds the Java heap
    regs[n].lo = lo; regs[n].hi = hi; n++;
  }
  fclose(f); return n;
}
static int overlaps_own(uint64_t a, uint64_t n) { return (a < own_hi[0] && a + n > own_lo[0]) || (a < own_hi[1] && a + n > own_lo[1]); }

// stop before the OS kills the game for eating all RAM
static int low_mem(void) {
  FILE *f = fopen("/proc/meminfo", "r"); if (!f) return 0;
  char l[128]; long kb = -1;
  while (fgets(l, sizeof l, f)) if (sscanf(l, "MemAvailable: %ld kB", &kb) == 1) break;
  fclose(f); return kb >= 0 && kb < 350 * 1024;
}

// read [a,a+n) into dst; unreadable pages are skipped by returning the readable prefix chunks via callback
typedef int (*Chunk)(uint64_t base, const uint8_t *p, size_t len, void *ctx);
static void walk(uint64_t lo, uint64_t hi, Chunk cb, void *ctx) {
  for (uint64_t a = lo; a < hi && !atomic_load(&cancel_f); a += BUFSZ) {
    size_t n = hi - a < BUFSZ ? hi - a : BUFSZ;
    if (overlaps_own(a, n)) { atomic_fetch_add(&prog_done, n); continue; }
    ssize_t g = rd(a, buf, n);
    if (g == (ssize_t)n) { if (cb(a, buf, n, ctx)) return; }
    else for (uint64_t p = a; p < a + n; p += 4096) {                 // some page vanished: go page by page
      ssize_t gp = rd(p, buf, 4096); if (gp > 0 && cb(p, buf, gp, ctx)) return;
    }
    atomic_fetch_add(&prog_done, n);
  }
}

// ---------- first scan ----------
typedef struct { Q q[6]; int use[6]; int snap; } FirstCtx;
static int first_chunk(uint64_t base, const uint8_t *p, size_t len, void *c) {
  FirstCtx *x = c; V zero = {0, 0};
  if (x->snap) {                                 // unknown initial value: dump to disk
    int fd = open(snap_path, O_WRONLY | O_APPEND | O_CREAT, 0600); if (fd < 0) return 1;
    uint64_t h[2] = {base, len}; ssize_t w1 = write(fd, h, 16), w2 = write(fd, p, len); close(fd);
    if (w1 != 16 || w2 != (ssize_t)len) return 1; return 0;
  }
  for (int t = 0; t < 6; t++) {
    if (!x->use[t]) continue;
    int sz = SZ[t];
    for (size_t i = 0; i + sz <= len; i += sz) {
      V cur = load(t, p + i);
      if (!test(&x->q[t], cur, zero)) continue;
      if (nres >= cap || ((nres & 0x3FFFFF) == 0x3FFFFF && low_mem())) { atomic_store(&truncated_f, 1); return 1; }
      res[nres].addr = PACK(base + i, t); res[nres].val = 0; memcpy(&res[nres].val, p + i, sz); nres++;
    }
  }
  return 0;
}
static int cmp_res(const void *a, const void *b) {
  const Res *x = a, *y = b; uint64_t xa = x->addr & AMASK, ya = y->addr & AMASK;
  return xa < ya ? -1 : xa > ya ? 1 : (int)RT(*x) - (int)RT(*y);
}
static int needs_value(int cond) { return cond == C_EXACT || cond == C_BIGGER || cond == C_SMALLER || cond == C_BETWEEN || cond == C_INCBY || cond == C_DECBY; }
// which types can this query run on? (a type is out if the text doesn't fit it, e.g. "1.5" for Byte)
static int prep(int type, int cond, const char *a, const char *b, Q *q, int *use) {
  int any = 0;
  for (int t = 0; t < 6; t++) {
    use[t] = 0; if (type != T_ALL && t != type) continue;
    q[t] = (Q){.cond = cond, .type = t, .eps = 0.5};
    int ok = !needs_value(cond) || parse(t, a, &q[t].a, &q[t].eps);
    if (ok && cond == C_BETWEEN) ok = parse(t, b, &q[t].b, 0);
    if (ok) { use[t] = 1; any = 1; }
  }
  return any;
}

int ms_first(int type, int cond, const char *a, const char *b) {
  if (!inited || atomic_exchange(&busy, 1)) return -3;
  static FirstCtx x; memset(&x, 0, sizeof x);
  if (type == T_ALL && cond == C_UNKNOWN) { atomic_store(&busy, 0); return -8; }
  if (cond == C_UNKNOWN) { x.use[type] = 1; x.q[type] = (Q){.cond = cond, .type = type, .eps = 0.5}; }
  else if (!prep(type, cond, a, b, x.q, x.use)) { atomic_store(&busy, 0); return -4; }
  x.snap = cond == C_UNKNOWN;
  nres = 0; mode = 0; rtype = type; atomic_store(&truncated_f, 0); atomic_store(&cancel_f, 0); unlink(snap_path);
  size_t nr = list_regions(); uint64_t tot = 0; for (size_t i = 0; i < nr; i++) tot += regs[i].hi - regs[i].lo;
  if (x.snap) {                                   // unknown initial value is limited by free storage only
    struct statvfs sv; char dir[600]; snprintf(dir, sizeof dir, "%s", snap_path); char *sl = strrchr(dir, '/'); if (sl) *sl = 0;
    uint64_t freeb = statvfs(dir, &sv) == 0 ? (uint64_t)sv.f_bavail * sv.f_frsize : 0;
    if (freeb < 300ull << 20 || tot > freeb - (256ull << 20)) { atomic_store(&busy, 0); return -2; }
  }
  atomic_store(&prog_done, 0); atomic_store(&prog_total, tot ? tot : 1);
  for (size_t i = 0; i < nr && !atomic_load(&cancel_f); i++) walk(regs[i].lo, regs[i].hi, first_chunk, &x);
  if (type == T_ALL && nres > 1) qsort(res, nres, sizeof(Res), cmp_res);      // keep address order for next scans
  mode = x.snap ? 2 : 1; nbak = 0;
  int r = atomic_load(&cancel_f) ? -5 : (x.snap ? 0 : nres > 2147483647u ? 2147483647 : (int)nres);
  atomic_store(&busy, 0); return r;
}

// ---------- next scan ----------
int ms_next(int cond, const char *a, const char *b) {
  if (!inited || mode == 0 || atomic_exchange(&busy, 1)) return -3;
  static Q q[6]; int use[6];
  if (!prep(rtype, cond, a, b, q, use)) { atomic_store(&busy, 0); return -4; }
  atomic_store(&cancel_f, 0);
  if (mode == 1) {
    if (nres <= 16000000) { memcpy(bak, res, nres * sizeof(Res)); nbak = nres; } else nbak = 0;   // undo only when it fits comfortably
    atomic_store(&prog_done, 0); atomic_store(&prog_total, nres ? nres : 1);
    uint64_t wlo = 0, whi = 0; size_t w = 0;
    for (size_t i = 0; i < nres && !atomic_load(&cancel_f); i++) {
      int t = RT(res[i]); uint64_t ad = RA(res[i]); int sz = SZ[t];
      if (!use[t]) continue;
      if (!(ad >= wlo && ad + sz <= whi)) {
        wlo = ad & ~4095ull; ssize_t g = rd(wlo, buf, BUFSZ);
        if (g < (ssize_t)(ad - wlo + sz)) { g = rd(wlo, buf, 4096); if (g < (ssize_t)(ad - wlo + sz)) { whi = 0; wlo = 0; continue; } }
        whi = wlo + g;
      }
      V cur = load(t, buf + (ad - wlo)), prev = load(t, (const uint8_t *)&res[i].val);
      if (test(&q[t], cur, prev)) { res[w].addr = PACK(ad, t); res[w].val = 0; memcpy(&res[w].val, buf + (ad - wlo), sz); w++; }
      if ((i & 0xFFFF) == 0) atomic_store(&prog_done, i);
    }
    nres = w;
  } else {                                                                     // compare against the disk snapshot
    int type = rtype, sz = SZ[type];
    int fd = open(snap_path, O_RDONLY); if (fd < 0) { atomic_store(&busy, 0); return -6; }
    off_t size = lseek(fd, 0, SEEK_END); lseek(fd, 0, SEEK_SET);
    atomic_store(&prog_done, 0); atomic_store(&prog_total, size > 0 ? size : 1); nres = 0; atomic_store(&truncated_f, 0);
    uint64_t h[2];
    while (read(fd, h, 16) == 16 && !atomic_load(&cancel_f)) {
      for (uint64_t off = 0; off < h[1]; off += BUFSZ) {
        size_t n = h[1] - off < BUFSZ ? h[1] - off : BUFSZ;
        ssize_t fr = read(fd, buf2, n); if (fr != (ssize_t)n) goto done;
        ssize_t g = rd(h[0] + off, buf, n);
        if (g == (ssize_t)n) for (size_t i = 0; i + sz <= n; i += sz) {
          V cur = load(type, buf + i), prev = load(type, buf2 + i);
          if (test(&q[type], cur, prev)) {
            if (nres >= cap || ((nres & 0x3FFFFF) == 0x3FFFFF && low_mem())) { atomic_store(&truncated_f, 1); goto done; }
            res[nres].addr = PACK(h[0] + off + i, type); res[nres].val = 0; memcpy(&res[nres].val, buf + i, sz); nres++;
          }
        }
        atomic_fetch_add(&prog_done, n);
      }
    }
  done:
    close(fd); unlink(snap_path); mode = 1; nbak = 0;
  }
  int r = atomic_load(&cancel_f) ? -5 : (int)nres;
  atomic_store(&busy, 0); return r;
}


// ---------- BigDouble money (mantissa double, then exponent integer) ----------
typedef struct { double lo[2], hi[2]; long long e[2]; int n; } BQ;
static int big_match(const BQ *q, const uint8_t *p) {
  double m; memcpy(&m, p, 8); if (!(m > 0)) return 0;            // also rejects NaN
  int64_t e64; int32_t e32; memcpy(&e64, p + 8, 8); memcpy(&e32, p + 8, 4);
  for (int k = 0; k < q->n; k++)
    if (m >= q->lo[k] && m <= q->hi[k] && (e64 == q->e[k] || (int64_t)e32 == q->e[k])) return 1;
  return 0;
}
static int big_chunk(uint64_t base, const uint8_t *p, size_t len, void *c) {
  const BQ *q = c;
  for (size_t i = 0; i + 16 <= len; i += 8) {
    if (!big_match(q, p + i)) continue;
    if (nres >= cap || ((nres & 0x3FFFFF) == 0x3FFFFF && low_mem())) { atomic_store(&truncated_f, 1); return 1; }
    res[nres].addr = PACK(base + i, T_F64); memcpy(&res[nres].val, p + i, 8); if (bexp) { int64_t e64; memcpy(&e64, p + i + 8, 8); int32_t e32; memcpy(&e32, p + i + 8, 4); bexp[nres] = e64 == (int64_t)e32 ? e64 : e32; } nres++;
  }
  return 0;
}
static void mkbq(BQ *q, double l1, double h1, long long e1, double l2, double h2, long long e2, int two) {
  q->n = two ? 2 : 1; q->lo[0] = l1; q->hi[0] = h1; q->e[0] = e1; q->lo[1] = l2; q->hi[1] = h2; q->e[1] = e2;
}
int ms_big_first(double l1, double h1, long long e1, double l2, double h2, long long e2, int two) {
  if (!inited || atomic_exchange(&busy, 1)) return -3;
  static BQ q; mkbq(&q, l1, h1, e1, l2, h2, e2, two);
  nres = 0; mode = 0; rtype = T_F64; atomic_store(&truncated_f, 0); atomic_store(&cancel_f, 0); unlink(snap_path);
  size_t nr = list_regions(); uint64_t tot = 0; for (size_t i = 0; i < nr; i++) tot += regs[i].hi - regs[i].lo;
  atomic_store(&prog_done, 0); atomic_store(&prog_total, tot ? tot : 1);
  for (size_t i = 0; i < nr && !atomic_load(&cancel_f); i++) walk(regs[i].lo, regs[i].hi, big_chunk, &q);
  mode = 1; nbak = 0;
  int r = atomic_load(&cancel_f) ? -5 : (nres > 2147483647u ? 2147483647 : (int)nres);
  atomic_store(&busy, 0); return r;
}
// how = 0: shown amount range (BQ); 1 increased, 2 decreased, 3 unchanged, 4 changed since the last scan
int ms_big_next(int how, double l1, double h1, long long e1, double l2, double h2, long long e2, int two) {
  if (!inited || mode != 1 || !bexp || atomic_exchange(&busy, 1)) return -3;
  BQ q; mkbq(&q, l1, h1, e1, l2, h2, e2, two); atomic_store(&cancel_f, 0);
  uint8_t b[16]; size_t total = 0;
  for (int pass = 0; pass < 2; pass++) {                       // pass 0 only counts, so a wrong narrowing never wipes the list
    size_t w = 0;
    for (size_t i = 0; i < nres && !atomic_load(&cancel_f); i++) {
      uint64_t ad = RA(res[i]);
      if (rd(ad, b, 16) != 16) continue;
      double m, pm; int64_t e, pe = bexp[i]; int32_t t32; memcpy(&m, b, 8); memcpy(&e, b + 8, 8); memcpy(&t32, b + 8, 4);
      memcpy(&pm, &res[i].val, 8);
      if (!(m > 0)) continue;
      if ((e >> 32) != 0 && (e >> 32) != -1) e = t32;                                 // int exponent followed by padding
      int keep;
      if (how == 0) keep = big_match(&q, b);
      else {
        int cmp = e != pe ? (e > pe ? 1 : -1) : (m > pm ? 1 : m < pm ? -1 : 0);      // normalised: exponent first, then mantissa
        keep = how == 1 ? cmp > 0 : how == 2 ? cmp < 0 : how == 3 ? cmp == 0 : cmp != 0;
      }
      if (!keep) continue;
      if (pass == 1) { res[w].addr = PACK(ad, T_F64); memcpy(&res[w].val, &m, 8); bexp[w] = e; }
      w++;
    }
    if (pass == 0) { total = w; if (total == 0 || atomic_load(&cancel_f)) break; } else nres = w;
  }
  nbak = 0;
  int r = atomic_load(&cancel_f) ? -5 : (int)(total ? nres : 0); atomic_store(&busy, 0); return r;
}
// keep only results [from, to): used to bisect which copy of a value the game really reads
int ms_keep(long from, long to) {
  if (!inited || mode != 1 || atomic_load(&busy)) return -3;
  if (to > (long)nres) to = (long)nres;
  if (from < 0 || from >= to) return -1;
  memmove(res, res + from, (to - from) * sizeof(Res));
  if (bexp) memmove(bexp, bexp + from, (to - from) * 8);
  nres = (size_t)(to - from); nbak = 0; return (int)nres;
}
int ms_big_write(uint64_t a, double m, long long e) {
  uint8_t b[16]; memcpy(b, &m, 8); memcpy(b + 8, &e, 8);
  return wr(a, b, 16) == 16 ? 0 : -1;
}
int ms_big_read(uint64_t a, char *out, size_t n) {
  uint8_t b[16]; if (rd(a, b, 16) != 16) { snprintf(out, n, "??"); return -1; }
  double m; int64_t e; memcpy(&m, b, 8); memcpy(&e, b + 8, 8); snprintf(out, n, "%.10g\t%lld", m, (long long)e); return 0;
}

void ms_cancel(void) { atomic_store(&cancel_f, 1); }
double ms_progress(void) { uint64_t t = atomic_load(&prog_total); return t ? (double)atomic_load(&prog_done) / t : 0; }
long ms_count(void) { return mode == 1 ? (long)nres : mode == 2 ? -2 : 0; }
int ms_truncated(void) { return atomic_load(&truncated_f); }
int ms_busy(void) { return atomic_load(&busy); }
int ms_type(void) { return rtype; }
int ms_has_scan(void) { return mode != 0; }
void ms_reset(void) { if (atomic_load(&busy)) return; nres = 0; nbak = 0; mode = 0; unlink(snap_path); }
int ms_undo(void) {
  if (atomic_load(&busy) || !nbak || mode != 1) return -1;
  memcpy(res, bak, nbak * sizeof(Res)); nres = nbak; nbak = 0; return (int)nres;
}

// ---------- rows / read / write ----------
int ms_read(uint64_t a, int t, char *out, size_t n) {
  uint8_t b[8]; if (rd(a, b, SZ[t]) != SZ[t]) { snprintf(out, n, "??"); return -1; }
  fmt(t, b, out, n); return 0;
}
// "addrhex\tcurrent\tprevious\n" per row
long ms_rows(long from, long cnt, char *out, size_t outsz) {
  if (atomic_load(&busy) || mode != 1) return 0;
  size_t used = 0; long rows = 0;
  for (long i = from; i < from + cnt && (size_t)i < nres; i++) {
    int t = RT(res[i]); char cur[48], prev[48]; ms_read(RA(res[i]), t, cur, sizeof cur); fmt(t, (const uint8_t *)&res[i].val, prev, sizeof prev);
    int w = snprintf(out + used, outsz - used, "%llx\t%s\t%s\t%d\n", (unsigned long long)RA(res[i]), cur, prev, t);
    if (w < 0 || used + w >= outsz) break; used += w; rows++;
  }
  return rows;
}
int ms_write(uint64_t a, int t, const char *text) {
  V v; if (!parse(t, text, &v, 0)) return -4;
  uint8_t b[8] = {0}; store(t, v, b);
  return wr(a, b, SZ[t]) == SZ[t] ? 0 : -1;
}

// ---------- freeze ----------
typedef struct { uint64_t addr; int type, on; uint8_t raw[8]; } Frz;
static Frz fz[256]; static pthread_t fz_t; static int fz_run; static pthread_mutex_t fz_mu = PTHREAD_MUTEX_INITIALIZER;
static void *fz_loop(void *a) {
  (void)a;
  for (;;) {
    pthread_mutex_lock(&fz_mu);
    for (int i = 0; i < 256; i++) if (fz[i].on) (void)wr(fz[i].addr, fz[i].raw, SZ[fz[i].type]);
    pthread_mutex_unlock(&fz_mu); usleep(25000);
  }
  return 0;
}
int ms_freeze(uint64_t a, int t, const char *text, int on) {
  pthread_mutex_lock(&fz_mu); int slot = -1, free_ = -1;
  for (int i = 0; i < 256; i++) { if (fz[i].on && fz[i].addr == a) slot = i; if (!fz[i].on && free_ < 0) free_ = i; }
  int rc = 0;
  if (!on) { if (slot >= 0) fz[slot].on = 0; }
  else {
    V v; if (!parse(t, text, &v, 0)) rc = -4;
    else if ((slot = slot >= 0 ? slot : free_) < 0) rc = -7;
    else { fz[slot].addr = a; fz[slot].type = t; memset(fz[slot].raw, 0, 8); store(t, v, fz[slot].raw); fz[slot].on = 1; }
  }
  pthread_mutex_unlock(&fz_mu);
  if (on && rc == 0 && !fz_run) { fz_run = 1; pthread_create(&fz_t, 0, fz_loop, 0); pthread_detach(fz_t); }
  return rc;
}

#ifdef __ANDROID__
#define J(n) JNIEXPORT JNICALL Java_sh_agent_Native_##n
static const char *S(JNIEnv *e, jstring s) { return s ? (*e)->GetStringUTFChars(e, s, 0) : 0; }
static void R(JNIEnv *e, jstring s, const char *c) { if (s && c) (*e)->ReleaseStringUTFChars(e, s, c); }
jint J(memInit)(JNIEnv *e, jclass c, jstring d) { const char *s = S(e, d); int r = ms_init(s); R(e, d, s); return r; }
jstring J(memError)(JNIEnv *e, jclass c) { char o[64]; snprintf(o, sizeof o, "step %d, errno %d", ms_init_step(), ms_init_errno()); return (*e)->NewStringUTF(e, o); }
jint J(scanBig)(JNIEnv *e, jclass c, jdouble l1, jdouble h1, jlong e1, jdouble l2, jdouble h2, jlong e2, jboolean two) { return ms_big_first(l1, h1, e1, l2, h2, e2, two); }
jint J(nextBig)(JNIEnv *e, jclass c, jint how, jdouble l1, jdouble h1, jlong e1, jdouble l2, jdouble h2, jlong e2, jboolean two) { return ms_big_next(how, l1, h1, e1, l2, h2, e2, two); }
jint J(writeBig)(JNIEnv *e, jclass c, jlong a, jdouble m, jlong ex) { return ms_big_write((uint64_t)a, m, ex); }
jstring J(readBig)(JNIEnv *e, jclass c, jlong a) { char o[96]; ms_big_read((uint64_t)a, o, sizeof o); return (*e)->NewStringUTF(e, o); }
jint J(keepRange)(JNIEnv *e, jclass c, jlong from, jlong to) { return ms_keep(from, to); }
jint J(scanFirst)(JNIEnv *e, jclass c, jint t, jint k, jstring a, jstring b) { const char *x = S(e, a), *y = S(e, b); int r = ms_first(t, k, x, y); R(e, a, x); R(e, b, y); return r; }
jint J(scanNext)(JNIEnv *e, jclass c, jint k, jstring a, jstring b) { const char *x = S(e, a), *y = S(e, b); int r = ms_next(k, x, y); R(e, a, x); R(e, b, y); return r; }
void J(scanCancel)(JNIEnv *e, jclass c) { ms_cancel(); }
jdouble J(scanProgress)(JNIEnv *e, jclass c) { return ms_progress(); }
jlong J(resultCount)(JNIEnv *e, jclass c) { return ms_count(); }
jboolean J(scanTruncated)(JNIEnv *e, jclass c) { return ms_truncated(); }
jboolean J(scanBusy)(JNIEnv *e, jclass c) { return ms_busy(); }
jboolean J(hasScan)(JNIEnv *e, jclass c) { return ms_has_scan(); }
jint J(scanType)(JNIEnv *e, jclass c) { return ms_type(); }
void J(scanReset)(JNIEnv *e, jclass c) { ms_reset(); }
jint J(scanUndo)(JNIEnv *e, jclass c) { return ms_undo(); }
jstring J(resultRows)(JNIEnv *e, jclass c, jlong from, jint n) { static char out[1 << 16]; out[0] = 0; ms_rows(from, n, out, sizeof out); return (*e)->NewStringUTF(e, out); }
jstring J(readValue)(JNIEnv *e, jclass c, jlong a, jint t) { char o[48]; ms_read((uint64_t)a, t, o, sizeof o); return (*e)->NewStringUTF(e, o); }
jint J(writeValue)(JNIEnv *e, jclass c, jlong a, jint t, jstring v) { const char *s = S(e, v); int r = ms_write((uint64_t)a, t, s); R(e, v, s); return r; }
jint J(freeze)(JNIEnv *e, jclass c, jlong a, jint t, jstring v, jboolean on) { const char *s = S(e, v); int r = ms_freeze((uint64_t)a, t, s, on); R(e, v, s); return r; }
#endif
