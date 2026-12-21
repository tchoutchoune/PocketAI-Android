#include "llama.h"
#include "llama-disk.h"
#include <chrono>
#include <cstdio>
#include <cstring>
#include <vector>
#include <sys/resource.h>
using Clock = std::chrono::steady_clock;
static auto now(){return Clock::now();}
static double elapsed(Clock::time_point t){return std::chrono::duration<double>(now()-t).count();}
static void status(const char * phase){
    struct rusage usage{};
    getrusage(RUSAGE_SELF,&usage);
    llama_disk::llama_disk_stats disk{};
    llama_disk::get_stats(&disk);
    printf("%s peak_RSS_KiB=%ld arena_bytes=%llu disk_bytes=%llu direct_io=%d\n",
       phase, usage.ru_maxrss,disk.arena_bytes,disk.bytes,disk.direct_io);
    fflush(stdout);
}
int main(int argc, char **argv){
    if(argc!=2) return 1;
    auto f = fopen(argv[1],"rb");
    if(!f) return 2;
    llama_backend_init();
    auto mp = llama_model_default_params();
    mp.n_gpu_layers=0; mp.use_extra_bufts=false;
    mp.load_mode=LLAMA_LOAD_MODE_MMAP;
    auto m = llama_model_load_from_file_ptr(f,mp);
    if(!m) return 3;
    status("LOAD");
    auto cp = llama_context_default_params();
    cp.n_ctx=512; cp.n_batch=32; cp.n_ubatch=32; cp.n_threads=4; cp.n_threads_batch=4;
    auto c=llama_init_from_model(m,cp);
    if(!c) return 4;
    const auto *v=llama_model_get_vocab(m);
    const char *q="The capital of France is";
    std::vector<llama_token> prompt(32);
    int n=llama_tokenize(v,q,strlen(q),prompt.data(),prompt.size(),true,false);
    if(n<=0) return 5;
    auto s=llama_sampler_init_greedy();
    auto start=now();
    if(llama_decode(c,llama_batch_get_one(prompt.data(),n))) return 6;
    printf("PREFILL seconds=%.3f tokens=%d\n",elapsed(start),n);
    start=now();
    for(int i=0;i<8;i++){
        auto t=llama_sampler_sample(s,c,-1);
        printf("TOKEN %d\n", t); fflush(stdout);
        if(i<7 && llama_decode(c,llama_batch_get_one(&t,1))) return 7;
    }
    printf("DECODE tokens_per_second=%.3f\n",7/elapsed(start));
    status("DONE");
    llama_sampler_free(s); llama_free(c); llama_model_free(m); fclose(f);
    llama_backend_free();
}
