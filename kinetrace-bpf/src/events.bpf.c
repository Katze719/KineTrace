// Only emit scheduler events for the running replay process.
#include <linux/bpf.h>
#include <bpf/bpf_helpers.h>
#include <bpf/bpf_core_read.h>
char LICENSE[] SEC("license") = "Dual BSD/GPL";
const volatile __u32 replay_tgid;

struct task_struct {
    int pid;
    int tgid;
} __attribute__((preserve_access_index));

struct event {
    __u64 ns;
    __u32 tid;
    __u32 cpu;
    __u32 kind;
    __u32 padding;
};
struct {
    __uint(type,BPF_MAP_TYPE_RINGBUF);
    __uint(max_entries,1<<22);
} events SEC(".maps");
struct {
    __uint(type,BPF_MAP_TYPE_ARRAY);
    __uint(max_entries,33);
    __type(key,__u32);
    __type(value,__u64);
} histogram SEC(".maps");
struct {
    __uint(type,BPF_MAP_TYPE_HASH);
    __uint(max_entries,64);
    __type(key,__u32);
    __type(value,__u64);
} starts SEC(".maps");

static __always_inline void emit(struct task_struct* task,__u32 kind){
    if(BPF_CORE_READ(task,tgid)!=replay_tgid)return;
    __u32 tid=BPF_CORE_READ(task,pid);
    struct event* e=bpf_ringbuf_reserve(&events,sizeof(*e),0);
    if(!e){
        __u32 lost=32;
        __u64* counter=bpf_map_lookup_elem(&histogram,&lost);
        if(counter)__sync_fetch_and_add(counter,1);
        return;
    }
    e->ns=bpf_ktime_get_ns();
    e->tid=tid;
    e->cpu=bpf_get_smp_processor_id();
    e->kind=kind;
    e->padding=0;
    bpf_ringbuf_submit(e,0);
}

SEC("raw_tp/sched_wakeup")
int wakeup(struct bpf_raw_tracepoint_args* ctx){
    emit((struct task_struct*)ctx->args[0],0);
    return 0;
}
SEC("raw_tp/sched_switch")
int switched(struct bpf_raw_tracepoint_args* ctx){
    emit((struct task_struct*)ctx->args[1],1);
    emit((struct task_struct*)ctx->args[2],2);
    return 0;
}

SEC("uprobe")
int start_step(void* ctx){
    __u32 tid=bpf_get_current_pid_tgid();
    __u64 now=bpf_ktime_get_ns();
    bpf_map_update_elem(&starts,&tid,&now,BPF_ANY);
    return 0;
}
SEC("uretprobe")
int end_step(void* ctx){
    __u32 tid=bpf_get_current_pid_tgid();
    __u64* start=bpf_map_lookup_elem(&starts,&tid);
    if(!start)return 0;
    __u64 us=(bpf_ktime_get_ns()-*start)/1000;
    __u32 bin=0;
    // Five comparisons keep the verifier state space bounded.
    if(us>=1ULL<<16){bin+=16;us>>=16;}
    if(us>=1ULL<<8){bin+=8;us>>=8;}
    if(us>=1ULL<<4){bin+=4;us>>=4;}
    if(us>=4){bin+=2;us>>=2;}
    if(us>=2)bin++;
    __u64* value=bpf_map_lookup_elem(&histogram,&bin);
    if(value)__sync_fetch_and_add(value,1);
    bpf_map_delete_elem(&starts,&tid);
    return 0;
}
