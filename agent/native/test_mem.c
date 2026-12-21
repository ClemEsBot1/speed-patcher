// host self-check for the scanner
#define _GNU_SOURCE
#include <assert.h>
#include <stdio.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
int ms_init(const char*); int ms_first(int,int,const char*,const char*); int ms_next(int,const char*,const char*);
long ms_count(void); long ms_rows(long,long,char*,size_t); int ms_write(uint64_t,int,const char*); int ms_freeze(uint64_t,int,const char*,int);
int ms_undo(void); int ms_big_first(double,double,long long,double,double,long long,int); int ms_big_next(int,double,double,long long,double,double,long long,int); int ms_big_write(uint64_t,double,long long); int ms_keep(long,long); int ms_big_read(uint64_t,char*,size_t); int ms_read(uint64_t,int,char*,size_t); void ms_reset(void);
static int has(uint64_t a){ static char o[1<<16]; long n=ms_rows(0,ms_count()>5000?5000:ms_count(),o,sizeof o); char k[32]; snprintf(k,sizeof k,"\n%llx\t",(unsigned long long)a); char*h=malloc(strlen(o)+2); h[0]='\n'; strcpy(h+1,o); int r=strstr(h,k)!=0; free(h); (void)n; return r; }
void ms_force_pvm(int);
int main(int argc,char**argv){
  assert(ms_init("/tmp")==0); if(argc>1){ ms_force_pvm(1); puts("mode: process_vm_readv"); } else puts("mode: /proc/self/mem");
  int32_t *arr = mmap(0, 1<<20, PROT_READ|PROT_WRITE, MAP_PRIVATE|MAP_ANONYMOUS, -1, 0);
  for (int i=0;i<1000;i++) arr[i]=i*7+3;
  arr[500]=123456789; arr[900]=123456789;
  int r=ms_first(2,0,"123456789",0); printf("first: %d hits\n", r); assert(r>=2);
  assert(has((uint64_t)&arr[500]) && has((uint64_t)&arr[900]));
  arr[500]=42;
  r=ms_next(0,"42",0); printf("next exact 42: %d hits\n", r); assert(has((uint64_t)&arr[500])); assert(!has((uint64_t)&arr[900]));
  assert(ms_undo()>=2);                                   // undo -> back to 123456789 candidates
  r=ms_next(5,0,0); printf("changed: %d\n", r); assert(has((uint64_t)&arr[500]) && !has((uint64_t)&arr[900]));
  assert(ms_write((uint64_t)&arr[900],2,"7")==0 && arr[900]==7);
  assert(ms_freeze((uint64_t)&arr[500],2,"99",1)==0); arr[500]=1; usleep(120000); printf("frozen value: %d\n", arr[500]); assert(arr[500]==99);
  ms_freeze((uint64_t)&arr[500],2,"",0); arr[500]=5; usleep(100000); assert(arr[500]==5);
  float *f=(float*)(arr+2000); f[10]=3.5f; ms_reset();
  r=ms_first(4,0,"3.5",0); printf("float 3.5: %d hits\n", r); assert(has((uint64_t)&f[10]));
  f[10]=4.5f; r=ms_next(7,0,0); assert(has((uint64_t)&f[10]));                 // increased
  // unknown initial value -> changed
  int32_t *u=arr+3000; u[0]=10; ms_reset(); r=ms_first(2,4,0,0); printf("snapshot: %d\n", r); assert(r==0);
  u[0]=11; r=ms_next(5,0,0); printf("snapshot changed: %d hits\n", r); assert(has((uint64_t)&u[0]));
  // all types at once: the same 100 stored as int, short, float and double must all be found, with their types
  { ms_reset(); int32_t *m=arr+5000; m[0]=100; ((int16_t*)(m+2))[0]=100; ((float*)(m+4))[0]=100.0f; ((double*)(m+6))[0]=100.0;
    r=ms_first(6,0,"100",0); printf("all types 100: %d hits\n", r);
    static char o[1<<20]; long n=ms_rows(0,r>20000?20000:r,o,sizeof o); (void)n;
    char k[4][64]; snprintf(k[0],64,"%llx\t100\t100\t2\n",(unsigned long long)(uintptr_t)&m[0]); snprintf(k[1],64,"%llx\t100\t100\t1\n",(unsigned long long)(uintptr_t)(m+2));
    snprintf(k[2],64,"%llx\t100\t100\t4\n",(unsigned long long)(uintptr_t)(m+4)); snprintf(k[3],64,"%llx\t100\t100\t5\n",(unsigned long long)(uintptr_t)(m+6));
    for(int i=0;i<4;i++){ assert(strstr(o,k[i])); }
    ((float*)(m+4))[0]=250.5f; m[0]=7; r=ms_next(5,0,0); printf("changed (all types): %d\n", r);
    snprintf(k[2],64,"%llx\t250.5\t250.5\t4\n",(unsigned long long)(uintptr_t)(m+4)); ms_rows(0,r>20000?20000:r,o,sizeof o); assert(strstr(o,k[2]));
    assert(ms_first(6,0,"1.5",0)>=0); assert(ms_first(6,4,0,0)==-8); }
  // BigDouble: 12.45K = mantissa 1.245, exponent 4 (stored as double + long)
  { struct { double m; long long e; } *bd=(void*)(arr+6000); bd->m=1.2452; bd->e=4; ms_reset();
    r=ms_first(5,3,"0",0); (void)r; ms_reset();
    r=ms_big_first(1.2445,1.2460,4,0,0,0,0); printf("bigdouble first: %d\n", r); assert(r>=1 && has((uint64_t)bd));
    bd->m=1.3011; r=ms_big_next(0,1.3005,1.3015,4,0,0,0,0); assert(r>=1 && has((uint64_t)bd));
    // quick narrowing without typing amounts: increased / unchanged / decreased (exponent rollover counts as increase)
    r=ms_big_next(1,0,0,0,0,0,0,0); assert(r==0 && ms_count()>=1);   /* nothing went up: list must survive */
    bd->m=1.4; r=ms_big_next(1,0,0,0,0,0,0,0); assert(r>=1 && has((uint64_t)bd));
    r=ms_big_next(3,0,0,0,0,0,0,0); assert(r>=1 && has((uint64_t)bd));
    bd->m=1.1; r=ms_big_next(2,0,0,0,0,0,0,0); assert(r>=1 && has((uint64_t)bd));
    bd->m=1.0; bd->e=5; r=ms_big_next(1,0,0,0,0,0,0,0); assert(r>=1 && has((uint64_t)bd)); bd->m=1.3011; bd->e=4;
    bd->m=1.3011; bd->e=4; assert(ms_big_write((uint64_t)bd, 9.99, 30)==0 && bd->m==9.99 && bd->e==30);
    char o2[96]; ms_big_read((uint64_t)bd,o2,sizeof o2); printf("read back: %s\n", o2);
    { /* 3 copies of the same cash, only one 'real': bisect with keep */
      struct { double m; long long e; } *c3=(void*)(arr+6200); for(int k=0;k<3;k++){ c3[k].m=2.5; c3[k].e=6; }
      ms_reset(); int n=ms_big_first(2.4,2.6,6,0,0,0,0); assert(n>=3); assert(ms_keep(1,n)>=1);
      assert(ms_count()==n-1); }
    struct { double m; int e; int pad; } *b32=(void*)(arr+6100); b32->m=5.5; b32->e=7; b32->pad=0; ms_reset();
    r=ms_big_first(5.4,5.6,7,0,0,0,0); assert(has((uint64_t)b32)); }
  puts("PASS"); return 0; }
