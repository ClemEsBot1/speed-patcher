#!/bin/bash
# Host (glibc x86_64) self-check: GOT patching must scale time seen by a dlopen'd lib.
set -e
SRC="$(cd "$(dirname "$0")" && pwd)"; D=$(mktemp -d /tmp/shtest.XXXX); cd "$D"
cat > timer.c <<'EOF'
#include <time.h>
#include <sys/time.h>
long now_ns(void){struct timespec t;clock_gettime(CLOCK_MONOTONIC,&t);return t.tv_sec*1000000000L+t.tv_nsec;}
#include <unistd.h>
void nap(void){usleep(100000);}
void nap2(void){struct timespec t={0,100000000};nanosleep(&t,0);}
long now_us(void){struct timeval t;gettimeofday(&t,0);return t.tv_sec*1000000L+t.tv_usec;}
EOF
cat > main.c <<'EOF'
#include <dlfcn.h>
#include <stdio.h>
#include <unistd.h>
#include <assert.h>
#include <time.h>
void sh_start(void); void sh_set_speed(double);
int main(void){
  void *h=dlopen(LIBP,RTLD_NOW); long(*ns)(void)=dlsym(h,"now_ns"); long(*us)(void)=dlsym(h,"now_us");
  sh_start(); usleep(800000);                     // let scanner patch
  long a=ns(); usleep(200000); long b=ns(); double d1=(b-a)/1e6;
  sh_set_speed(3.0); long c=ns(); long u0=us(); usleep(200000); long d=ns(); long u1=us();
  double d3=(d-c)/1e6, du=(u1-u0)/1e3;
  void(*nap)(void)=dlsym(h,"nap"),(*nap2)(void)=dlsym(h,"nap2"); struct timespec r0,r1;
  clock_gettime(CLOCK_MONOTONIC,&r0); nap(); clock_gettime(CLOCK_MONOTONIC,&r1); double n1=(r1.tv_sec-r0.tv_sec)*1e3+(r1.tv_nsec-r0.tv_nsec)/1e6;
  clock_gettime(CLOCK_MONOTONIC,&r0); nap2(); clock_gettime(CLOCK_MONOTONIC,&r1); double n2=(r1.tv_sec-r0.tv_sec)*1e3+(r1.tv_nsec-r0.tv_nsec)/1e6;
  printf("usleep(100ms)@3x: %.0f ms, nanosleep: %.0f ms (want ~33)\n",n1,n2); assert(n1>25&&n1<50); assert(n2>25&&n2<50);
  printf("speed1: %.0f ms (want ~200)  speed3: %.0f ms mono, %.0f ms tod (want ~600)\n",d1,d3,du);
  assert(d1>180&&d1<260); assert(d3>540&&d3<720); assert(du>540&&du<720);
  puts("PASS"); return 0;}
EOF
gcc -shared -fPIC -o libtimer.so timer.c
gcc -O2 -fPIC -shared -DSH_PREFIX="\"$D/\"" -o libspeedhack.so "$SRC/speedhack.c" -ldl -lpthread
gcc -DLIBP="\"$D/libtimer.so\"" -o main main.c ./libspeedhack.so -ldl -Wl,-rpath,"$D"
./main; rm -rf "$D"
