#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <sys/socket.h>
#include <sys/time.h>

JNIEXPORT jint JNICALL
Java_dev_flutterlauncher_contract_DescriptorOptions_timeout(JNIEnv *env, jobject self, jint fd,
                                                           jboolean sending, jint millis) {
    (void)env;
    (void)self;
    struct timeval duration = {millis / 1000, (millis % 1000) * 1000};
    return setsockopt(fd, SOL_SOCKET, sending ? SO_SNDTIMEO : SO_RCVTIMEO,
                      &duration, sizeof(duration)) == 0 ? 0 : errno;
}

JNIEXPORT jint JNICALL
Java_dev_flutterlauncher_contract_DescriptorOptions_flags(JNIEnv *env, jobject self, jint fd) {
    (void)env;
    (void)self;
    int result = fcntl(fd, F_GETFL);
    return result < 0 ? -errno : result;
}
