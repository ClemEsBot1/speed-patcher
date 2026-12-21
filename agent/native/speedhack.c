// Speedhack native agent. Patches GOT/PLT slots of the game's own libs so their
// clock_gettime / gettimeofday return scaled time, and converts absolute
// timed-wait deadlines back to real time so waits don't stall.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <link.h>
#include <pthread.h>
#include <semaphore.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <jni.h>
#endif

#ifndef SH_PREFIX
#define SH_PREFIX "/data/"
#endif

#ifdef __LP64__
typedef Elf64_Rela Rel_t; typedef Elf64_Sym Sym_t;
#define R_SYM(i) ELF64_R_SYM(i)
#define R_TYP(i) ELF64_R_TYPE(i)
#define DT_REL_ DT_RELA
#define DT_RELSZ_ DT_RELASZ
#else
typedef Elf32_Rel Rel_t; typedef Elf32_Sym Sym_t;
#define R_SYM(i) ELF32_R_SYM(i)
#define R_TYP(i) ELF32_R_TYPE(i)
#define DT_REL_ DT_REL
#define DT_RELSZ_ DT_RELSZ
#endif

#if defined(__aarch64__)
#define T_SLOT R_AARCH64_JUMP_SLOT
#define T_GLOB R_AARCH64_GLOB_DAT
#define T_ABS  R_AARCH64_ABS64
#elif defined(__arm__)
#define T_SLOT R_ARM_JUMP_SLOT
#define T_GLOB R_ARM_GLOB_DAT
#define T_ABS  R_ARM_ABS32
#elif defined(__x86_64__)
#define T_SLOT R_X86_64_JUMP_SLOT
#define T_GLOB R_X86_64_GLOB_DAT
#define T_ABS  R_X86_64_64
#else
#define T_SLOT R_386_JMP_SLOT
#define T_GLOB R_386_GLOB_DAT
#define T_ABS  R_386_32
#endif

// ---------- time scaling ----------
#define NCLK 8
typedef struct { int64_t r, v; double s; int init; } Clk;
static Clk clk[NCLK];
static atomic_flag lk = ATOMIC_FLAG_INIT;
static _Atomic uint64_t speed_bits;          // double, bit-cast (no tearing on 32-bit)
static _Atomic int scope;
static _Atomic int skip_mode;                // 0 = auto, N = present every Nth frame (1 = all)
static _Atomic int auto_n = 1;
static _Atomic int turbo = 1;                // relative-sleep scaling + vsync off
static _Atomic uint64_t frames, fps_bits;     // frame counter (eglSwapBuffers), smoothed fps                    // 0 = game libs only, 1 = also ART/libutils (Java time)

static double get_speed(void) { uint64_t b = atomic_load(&speed_bits); double d; memcpy(&d, &b, 8); return d; }
static void spin(void) { while (atomic_flag_test_and_set(&lk)) {} }
static void unspin(void) { atomic_flag_clear(&lk); }

static int (*r_cgt)(clockid_t, struct timespec *);
static int (*r_gtod)(struct timeval *, void *);
static int (*r_cond)(pthread_cond_t *, pthread_mutex_t *, const struct timespec *);
static int (*r_cond_mono)(pthread_cond_t *, pthread_mutex_t *, const struct timespec *);
static int (*r_sem)(sem_t *, const struct timespec *);
static int (*r_mtx)(pthread_mutex_t *, const struct timespec *);
static int (*r_nsleep)(const struct timespec *, struct timespec *);
static int (*r_usleep)(useconds_t);
static int (*r_cnsleep)(clockid_t, int, const struct timespec *, struct timespec *);
static unsigned (*r_swap)(void *, void *);
static unsigned (*r_swapint)(void *, int);
static void *(*r_curdpy)(void);
static void (*r_flush)(void);

static int idx_of(clockid_t id) {
  switch (id) { case 0: return 0; case 1: return 1; case 4: return 4; case 5: return 5;
                case 6: return 6; case 7: return 7; default: return -1; }
}
static void rebase(Clk *c, int64_t real, double sp) {
  if (!c->init) { c->r = c->v = real; c->s = sp; c->init = 1; }
  else if (c->s != sp) { c->v += (int64_t)((double)(real - c->r) * c->s); c->r = real; c->s = sp; }
}
static int64_t scale_ns(int i, int64_t real) {
  double sp = get_speed(); spin(); Clk *c = &clk[i]; rebase(c, real, sp);
  int64_t v = c->v + (int64_t)((double)(real - c->r) * sp); unspin(); return v;
}
static int64_t unscale_ns(int i, clockid_t id, int64_t d) {   // virtual deadline -> real deadline
  struct timespec t; r_cgt(id, &t);
  int64_t now = (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec;
  double sp = get_speed(); spin(); Clk *c = &clk[i];
  if (!c->init) { unspin(); return d; }
  rebase(c, now, sp);
  int64_t r = c->r + (int64_t)((double)(d - c->v) / sp); unspin(); return r;
}

static int h_cgt(clockid_t id, struct timespec *ts) {
  int rc = r_cgt(id, ts); int i = idx_of(id);
  if (rc == 0 && ts && i >= 0) {
    int64_t v = scale_ns(i, (int64_t)ts->tv_sec * 1000000000LL + ts->tv_nsec);
    ts->tv_sec = v / 1000000000LL; ts->tv_nsec = v % 1000000000LL;
  }
  return rc;
}
static int h_gtod(struct timeval *tv, void *tz) {
  int rc = r_gtod(tv, tz);
  if (rc == 0 && tv) {
    int64_t v = scale_ns(0, (int64_t)tv->tv_sec * 1000000000LL + (int64_t)tv->tv_usec * 1000);
    tv->tv_sec = v / 1000000000LL; tv->tv_usec = (v % 1000000000LL) / 1000;
  }
  return rc;
}
// deadline domain guessed from magnitude: wall clock is > 1e9 s, uptime never is
static struct timespec fix_dl(const struct timespec *a) {
  struct timespec o = *a; int realtime = a->tv_sec > 1000000000LL;
  int64_t r = unscale_ns(realtime ? 0 : 1, realtime ? CLOCK_REALTIME : CLOCK_MONOTONIC,
                         (int64_t)a->tv_sec * 1000000000LL + a->tv_nsec);
  o.tv_sec = r / 1000000000LL; o.tv_nsec = r % 1000000000LL; return o;
}
#define WAIT_HOOK(name, real, ...) { struct timespec t; const struct timespec *p = a; if (a) { t = fix_dl(a); p = &t; } return real(__VA_ARGS__, p); }
static int h_cond(pthread_cond_t *c, pthread_mutex_t *m, const struct timespec *a) WAIT_HOOK(cond, r_cond, c, m)
static int h_cond_mono(pthread_cond_t *c, pthread_mutex_t *m, const struct timespec *a) WAIT_HOOK(cm, r_cond_mono, c, m)
static int h_sem(sem_t *s, const struct timespec *a) WAIT_HOOK(sem, r_sem, s)
static int h_mtx(pthread_mutex_t *m, const struct timespec *a) WAIT_HOOK(mtx, r_mtx, m)


// ---- turbo: relative sleeps shrink with speed (capped so helper threads don't spin) ----
static double sleep_factor(void) {
  double sp = get_speed(); if (!atomic_load(&turbo)) return 1.0;
  return sp > 20.0 ? 20.0 : sp;
}
static struct timespec shrink(const struct timespec *t, double f) {
  int64_t ns = (int64_t)t->tv_sec * 1000000000LL + t->tv_nsec, o = ns;
  ns = (int64_t)((double)ns / f); if (o > 0 && ns < 20000) ns = o < 20000 ? o : 20000;
  struct timespec r = { ns / 1000000000LL, ns % 1000000000LL }; return r;
}
static int h_nsleep(const struct timespec *req, struct timespec *rem) {
  double f = sleep_factor(); if (!req || f == 1.0) return r_nsleep(req, rem);
  struct timespec t = shrink(req, f), lr = {0, 0}; int rc = r_nsleep(&t, rem ? &lr : 0);
  if (rc && rem) { int64_t n = (int64_t)((double)(lr.tv_sec * 1000000000LL + lr.tv_nsec) * f); rem->tv_sec = n / 1000000000LL; rem->tv_nsec = n % 1000000000LL; }
  return rc;
}
static int h_usleep(useconds_t us) {
  double f = sleep_factor(); if (f == 1.0 || us == 0) return r_usleep(us);
  useconds_t n = (useconds_t)((double)us / f); if (n < 20) n = us < 20 ? us : 20; return r_usleep(n);
}
static int h_cnsleep(clockid_t id, int flags, const struct timespec *req, struct timespec *rem) {
  if (!req || !atomic_load(&turbo)) return r_cnsleep(id, flags, req, rem);
  struct timespec t;
  if (flags & TIMER_ABSTIME) { int i = idx_of(id); if (i < 0) return r_cnsleep(id, flags, req, rem);
    int64_t r = unscale_ns(i, id, (int64_t)req->tv_sec * 1000000000LL + req->tv_nsec); t.tv_sec = r / 1000000000LL; t.tv_nsec = r % 1000000000LL;
    return r_cnsleep(id, flags, &t, rem); }
  double f = sleep_factor(); if (f == 1.0) return r_cnsleep(id, flags, req, rem);
  t = shrink(req, f); return r_cnsleep(id, flags, &t, 0);
}

// ---- frame counter + vsync unlock ----
static _Atomic int swap_applied;   // 1 once we forced swap interval 0
static unsigned h_swap(void *dpy, void *surf) {
  uint64_t n = atomic_fetch_add(&frames, 1);
  int m = atomic_load(&skip_mode), k = m ? m : atomic_load(&auto_n);
  if (k > 1 && (n % (uint64_t)k) != 0) { if (r_flush) r_flush(); return 1; }   // drop this present, keep simulating
  int want = atomic_load(&turbo) && get_speed() > 1.0;
  if (want != atomic_load(&swap_applied) && r_swapint) {
    void *d = r_curdpy ? r_curdpy() : dpy; r_swapint(d ? d : dpy, want ? 0 : 1); atomic_store(&swap_applied, want);
  }
  return r_swap(dpy, surf);
}
static unsigned h_swapint(void *dpy, int interval) {
  if (atomic_load(&turbo) && get_speed() > 1.0) { atomic_store(&swap_applied, 1); interval = 0; }
  return r_swapint(dpy, interval);
}

typedef struct { const char *name; void *hook; void **real; } Hook;
static Hook hooks[] = {
  {"clock_gettime", h_cgt, (void **)&r_cgt}, {"gettimeofday", h_gtod, (void **)&r_gtod},
  {"pthread_cond_timedwait", h_cond, (void **)&r_cond},
  {"pthread_cond_timedwait_monotonic_np", h_cond_mono, (void **)&r_cond_mono},
  {"sem_timedwait", h_sem, (void **)&r_sem}, {"pthread_mutex_timedlock", h_mtx, (void **)&r_mtx},
  {"nanosleep", h_nsleep, (void **)&r_nsleep}, {"usleep", h_usleep, (void **)&r_usleep},
  {"clock_nanosleep", h_cnsleep, (void **)&r_cnsleep},
  {"eglSwapBuffers", h_swap, (void **)&r_swap}, {"eglSwapInterval", h_swapint, (void **)&r_swapint},
};
#define NH (sizeof hooks / sizeof hooks[0])

// ---------- GOT patching ----------
static int prot_of(uintptr_t a) {
  FILE *f = fopen("/proc/self/maps", "r"); if (!f) return PROT_READ | PROT_WRITE;
  char l[512]; int p = PROT_READ | PROT_WRITE;
  while (fgets(l, sizeof l, f)) {
    unsigned long s, e; char pr[8];
    if (sscanf(l, "%lx-%lx %7s", &s, &e, pr) == 3 && a >= s && a < e) {
      p = (pr[0] == 'r' ? PROT_READ : 0) | (pr[1] == 'w' ? PROT_WRITE : 0) | (pr[2] == 'x' ? PROT_EXEC : 0); break;
    }
  }
  fclose(f); return p;
}
typedef struct { void **slot; void *orig; } Patched;
static Patched patched[4096]; static int npatched;   // for undo when scope goes back to 0

static void patch_slot(void **slot, void *hook) {
  if (*slot == hook || npatched >= 4096) return;
  long pg = sysconf(_SC_PAGESIZE); uintptr_t page = (uintptr_t)slot & ~(uintptr_t)(pg - 1);
  int old = prot_of((uintptr_t)slot);
  if (mprotect((void *)page, pg, PROT_READ | PROT_WRITE) != 0) return;
  patched[npatched].slot = slot; patched[npatched].orig = *slot; npatched++;
  *slot = hook;
  mprotect((void *)page, pg, old);
}
static void restore_all(void) {
  for (int i = 0; i < npatched; i++) {
    void **s = patched[i].slot; long pg = sysconf(_SC_PAGESIZE); uintptr_t page = (uintptr_t)s & ~(uintptr_t)(pg - 1);
    int old = prot_of((uintptr_t)s);
    if (mprotect((void *)page, pg, PROT_READ | PROT_WRITE) == 0) { *s = patched[i].orig; mprotect((void *)page, pg, old); }
  }
  npatched = 0;
}

static uintptr_t abs_addr(uintptr_t base, uintptr_t d) { return d >= base ? d : base + d; }  // bionic: offsets, glibc: absolute

static void patch_rels(const Rel_t *rel, size_t bytes, uintptr_t base, const Sym_t *sym, const char *str) {
  for (size_t i = 0; i < bytes / sizeof(Rel_t); i++) {
    unsigned t = R_TYP(rel[i].r_info); if (t != T_SLOT && t != T_GLOB && t != T_ABS) continue;
    unsigned si = R_SYM(rel[i].r_info); if (!si) continue;
    const char *n = str + sym[si].st_name;
    for (size_t h = 0; h < NH; h++)
      if (*hooks[h].real && !strcmp(n, hooks[h].name)) patch_slot((void **)(base + rel[i].r_offset), hooks[h].hook);
  }
}
static int wanted(const char *name) {
  if (!name || !*name || strstr(name, "libspeedhack")) return 0;
  if (!strncmp(name, SH_PREFIX, strlen(SH_PREFIX))) return 1;
  if (!atomic_load(&scope)) return 0;
  static const char *sys[] = {"/libart.so", "/libandroid_runtime.so", "/libutils.so", "/libc++.so"};
  for (size_t i = 0; i < sizeof sys / sizeof *sys; i++) if (strstr(name, sys[i])) return 1;
  return 0;
}
static int each_module(struct dl_phdr_info *info, size_t sz, void *arg) {
  (void)sz; (void)arg; if (!wanted(info->dlpi_name)) return 0;
  const ElfW(Dyn) *dyn = 0;
  for (int i = 0; i < info->dlpi_phnum; i++)
    if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) dyn = (void *)(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
  if (!dyn) return 0;
  uintptr_t base = info->dlpi_addr, jmprel = 0, rela = 0, symtab = 0, strtab = 0; size_t pltsz = 0, relasz = 0;
  for (; dyn->d_tag != DT_NULL; dyn++) switch (dyn->d_tag) {
    case DT_JMPREL: jmprel = dyn->d_un.d_ptr; break; case DT_PLTRELSZ: pltsz = dyn->d_un.d_val; break;
    case DT_REL_: rela = dyn->d_un.d_ptr; break; case DT_RELSZ_: relasz = dyn->d_un.d_val; break;
    case DT_SYMTAB: symtab = dyn->d_un.d_ptr; break; case DT_STRTAB: strtab = dyn->d_un.d_ptr; break;
  }
  if (!symtab || !strtab) return 0;
  const Sym_t *sym = (void *)abs_addr(base, symtab); const char *str = (void *)abs_addr(base, strtab);
  if (jmprel) patch_rels((void *)abs_addr(base, jmprel), pltsz, base, sym, str);
  if (rela) patch_rels((void *)abs_addr(base, rela), relasz, base, sym, str);
  return 0;
}

static void resolve(void) {   // libEGL may load after us: retry every scan
  if (!r_swap) r_swap = dlsym(RTLD_DEFAULT, "eglSwapBuffers");
  if (!r_swapint) r_swapint = dlsym(RTLD_DEFAULT, "eglSwapInterval");
  if (!r_flush) r_flush = dlsym(RTLD_DEFAULT, "glFlush");
  if (!r_curdpy) r_curdpy = dlsym(RTLD_DEFAULT, "eglGetCurrentDisplay");
}
static int64_t mono_now(void) { struct timespec t; r_cgt(CLOCK_MONOTONIC, &t); return (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec; }
static void *scanner(void *a) {
  (void)a; int last = 0; uint64_t pf = 0; int64_t pt = mono_now();
  for (;;) {
    resolve();
    int64_t now = mono_now(); uint64_t f = atomic_load(&frames);
    if (now - pt >= 400000000LL) {
      double inst = (double)(f - pf) * 1e9 / (double)(now - pt), old; uint64_t b = atomic_load(&fps_bits); memcpy(&old, &b, 8);
      double nv = old > 0 ? old * 0.5 + inst * 0.5 : inst; memcpy(&b, &nv, 8); atomic_store(&fps_bits, b); pf = f; pt = now;
      int an = (int)(nv / 30.0 + 0.5); atomic_store(&auto_n, get_speed() > 1.0 && an > 1 ? (an > 16 ? 16 : an) : 1);
    }
    int s = atomic_load(&scope);
    if (last && !s) restore_all();
    last = s; dl_iterate_phdr(each_module, 0); r_usleep(250000);
  }
  return 0;
}

// ---------- public ----------
void sh_set_speed(double s) { if (s < 0.01) s = 0.01; uint64_t b; memcpy(&b, &s, 8); atomic_store(&speed_bits, b); }
void sh_set_scope(int s) { atomic_store(&scope, s); }
void sh_set_skip(int n) { atomic_store(&skip_mode, n < 0 ? 0 : n > 64 ? 64 : n); }
void sh_set_turbo(int t) { atomic_store(&turbo, t); }
double sh_fps(void) { uint64_t b = atomic_load(&fps_bits); double d; memcpy(&d, &b, 8); return atomic_load(&frames) ? d : 0.0; }
void sh_start(void) {
  static int started; if (started++) return;
  sh_set_speed(1.0);
  r_cgt = dlsym(RTLD_DEFAULT, "clock_gettime"); r_gtod = dlsym(RTLD_DEFAULT, "gettimeofday");
  r_cond = dlsym(RTLD_DEFAULT, "pthread_cond_timedwait");
  r_cond_mono = dlsym(RTLD_DEFAULT, "pthread_cond_timedwait_monotonic_np");
  r_nsleep = dlsym(RTLD_DEFAULT, "nanosleep"); r_usleep = dlsym(RTLD_DEFAULT, "usleep"); r_cnsleep = dlsym(RTLD_DEFAULT, "clock_nanosleep");
  r_sem = dlsym(RTLD_DEFAULT, "sem_timedwait"); r_mtx = dlsym(RTLD_DEFAULT, "pthread_mutex_timedlock");
  pthread_t t; pthread_create(&t, 0, scanner, 0); pthread_detach(t);
}

#ifdef __ANDROID__
JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *r) { (void)vm; (void)r; sh_start(); return JNI_VERSION_1_6; }
JNIEXPORT void JNICALL Java_sh_agent_Native_setSpeed(JNIEnv *e, jclass c, jdouble s) { (void)e; (void)c; sh_set_speed(s); }
JNIEXPORT void JNICALL Java_sh_agent_Native_setScope(JNIEnv *e, jclass c, jint s) { (void)e; (void)c; sh_set_scope(s); }
JNIEXPORT void JNICALL Java_sh_agent_Native_setTurbo(JNIEnv *e, jclass c, jint s) { (void)e; (void)c; sh_set_turbo(s); }
JNIEXPORT void JNICALL Java_sh_agent_Native_setSkip(JNIEnv *e, jclass c, jint n) { (void)e; (void)c; sh_set_skip(n); }
JNIEXPORT jdouble JNICALL Java_sh_agent_Native_fps(JNIEnv *e, jclass c) { (void)e; (void)c; return sh_fps(); }
#endif
