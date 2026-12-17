#include <android/sharedmem.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stdatomic.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#define JNI_NAME(n) Java_dev_flutterlauncher_contract_LayerMemory_##n
#define API __attribute__((visibility("default")))
#define LIMIT 256
#define MAGIC 0x4c595201
_Static_assert(ATOMIC_LLONG_LOCK_FREE == 2, "Requires lock-free 64-bit atomic words");
typedef _Atomic uint64_t word;
typedef struct {
    word *base;
    int64_t id;
    int bytes, capacity, stride, writer;
    size_t length;
} Mapping;

// Map/unmap runs on the local platform thread. Flutter never waits for it.
// Separate slots allow a reader to attach after its Dart handle has opened.
static pthread_rwlock_t lock = PTHREAD_RWLOCK_INITIALIZER;
static Mapping maps[LIMIT];

API int64_t launcher_now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_BOOTTIME, &t);
    return t.tv_sec * INT64_C(1000000000) + t.tv_nsec;
}

static Mapping *find(int64_t id) {
    for (int i = 0; i < LIMIT; i++) if (maps[i].id == id) return &maps[i];
    return NULL;
}

JNIEXPORT jint JNICALL JNI_NAME(attach)(JNIEnv *env, jobject self, jlong id, jint fd, jint bytes, jint capacity, jlong epoch) {
    (void)env;
    (void)self;
    if (!id || bytes < 1 || bytes > 4096 || capacity < 1 || capacity > 256 || bytes * capacity > 262144) return -1;
    int writer = fd < 0;
    int stride = 3 + (bytes + 7) / 8;
    size_t length = (4 + capacity * stride) * sizeof(word);
    if (writer) fd = ASharedMemory_create("launcher-layer", length);
    if (fd < 0 || ASharedMemory_getSize(fd) != length) goto fail;
    word *base = mmap(NULL, length, PROT_READ | (writer ? PROT_WRITE : 0), MAP_SHARED, fd, 0);
    if (base == MAP_FAILED) goto fail;
    if (writer) {
        if (ASharedMemory_setProt(fd, PROT_READ) < 0) goto unmap;
        base[1] = epoch;
        base[2] = ((uint64_t)bytes << 32) | (unsigned)capacity;
        base[3] = 0;
        base[0] = MAGIC;
    } else if (base[0] != MAGIC || base[1] != (uint64_t)epoch ||
               base[2] != (((uint64_t)bytes << 32) | (unsigned)capacity)) goto unmap;
    pthread_rwlock_wrlock(&lock);
    Mapping *m = find(id);
    if (!m) m = find(0);
    if (m) {
        if (m->base) munmap(m->base, m->length);
        *m = (Mapping){base, id, bytes, capacity, stride, writer, length};
    }
    pthread_rwlock_unlock(&lock);
    if (m) return fd;
unmap:
    munmap(base, length);
fail:
    if (writer && fd >= 0) close(fd);
    return -1;
}

JNIEXPORT void JNICALL JNI_NAME(detach)(JNIEnv *env, jobject self, jlong id) {
    (void)env;
    (void)self;
    if (!id) return;
    pthread_rwlock_wrlock(&lock);
    Mapping *m = find(id);
    if (m) {
        munmap(m->base, m->length);
        memset(m, 0, sizeof(*m));
    }
    pthread_rwlock_unlock(&lock);
}

// One Dart writer. An odd guard marks an overwrite. Atomic payload words
// avoid racing plain loads/stores even when a slow reader loses a full ring.
API int64_t launcher_write(int64_t id, const uint8_t *data, int bytes, int64_t source) {
    if (!id || pthread_rwlock_tryrdlock(&lock)) return -1;
    int64_t result = -1;
    Mapping *m = find(id);
    if (m && m->writer && bytes == m->bytes) {
        uint64_t seq = m->base[3] + 1;
        word *p = m->base + 4 + (seq % m->capacity) * m->stride;
        p[0] = seq * 2 + 1;
        p[1] = source;
        p[2] = launcher_now_ns();
        for (int i = 0; i < bytes; i += 8) {
            uint64_t v = 0;
            memcpy(&v, data + i, bytes - i < 8 ? bytes - i : 8);
            atomic_store_explicit(p + 3 + i/8, v, memory_order_relaxed);
        }
        p[0] = seq * 2;
        atomic_store_explicit(m->base + 3, seq, memory_order_release);
        result = seq;
    }
    pthread_rwlock_unlock(&lock);
    return result;
}

// after < 0 selects latest. Positive cutoffs select the newest matching source time.
// Output consists of epoch, sequence, source time, commit time and payload.
API int launcher_read(int64_t id, uint8_t *out, int length, int64_t after, int64_t cutoff) {
    if (!id || pthread_rwlock_tryrdlock(&lock)) return -1;
    int result = 0;
    Mapping *m = find(id);
    if (!m || length != m->bytes + 32) goto finish;
    for (int attempt = 0; attempt < 2; attempt++) {
        uint64_t end = atomic_load_explicit(m->base + 3, memory_order_acquire);
        if (!end || (after >= 0 && end <= (uint64_t)after)) break;
        uint64_t first = end > (unsigned)m->capacity ? end - m->capacity + 1 : 1;
        uint64_t seq = after < 0 ? end : (uint64_t)after + 1;
        if (seq < first) seq = first;
        if (cutoff >= 0) {
            seq = end;
            while (seq >= first && m->base[4 + (seq % m->capacity)*m->stride + 1] > (uint64_t)cutoff) seq--;
            if (seq < first) break;
        }
        word *p = m->base + 4 + (seq % m->capacity)*m->stride;
        result = -1;
        if (p[0] != seq * 2) continue;
        uint64_t header[] = {m->base[1], seq, p[1], p[2]};
        memcpy(out, header, 32);
        for (int i = 0; i < m->bytes; i += 8) {
            uint64_t v = atomic_load_explicit(p + 3 + i/8, memory_order_relaxed);
            memcpy(out + 32 + i, &v, m->bytes - i < 8 ? m->bytes - i : 8);
        }
        atomic_thread_fence(memory_order_seq_cst);
        if (p[0] == seq * 2) { result = 1; break; }
    }
finish:
    pthread_rwlock_unlock(&lock);
    return result;
}
