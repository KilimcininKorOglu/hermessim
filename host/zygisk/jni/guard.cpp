// Zygisk library of the HermesSIM host module. GPL-3.0-or-later.
//
// In system_server only: it loads hermessim-guard.dex from the module directory and starts its WakeGuard, which keeps
// Telecom from turning the screen on at the end of a call while box mode is on (host/android/guard). App processes
// are left alone, and the library unloads itself from every process once its work is done.
// A Java error here is cleared and logged: system_server must never stop because of this module.

#include <android/log.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cstdlib>

#include "zygisk.hpp"

namespace {

constexpr const char *kTag = "HermesSimHost";
constexpr const char *kDex = "hermessim-guard.dex";
constexpr const char *kEntry = "com.keremgok.hermessim.guard.WakeGuard";
// The dex has a few kilobytes; a bigger file is not ours.
constexpr off_t kMaxDex = 1 << 20;

void warn(const char *why) {
    __android_log_print(ANDROID_LOG_WARN, kTag, "box mode: call-end wake guard not started: %s", why);
}

// Reads n bytes, also when read() returns them in parts.
bool readAll(int fd, char *buf, size_t n) {
    size_t done = 0;
    while (done < n) {
        ssize_t got = read(fd, buf + done, n - done);
        if (got <= 0) return false;
        done += static_cast<size_t>(got);
    }
    return true;
}

// The whole dex in memory, or nullptr (already logged).
char *readDex(int dir, jsize *size) {
    int fd = openat(dir, kDex, O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        warn("cannot open hermessim-guard.dex");
        return nullptr;
    }
    struct stat st {};
    bool sized = fstat(fd, &st) == 0 && st.st_size > 0 && st.st_size <= kMaxDex;
    char *buf = sized ? static_cast<char *>(malloc(static_cast<size_t>(st.st_size))) : nullptr;
    bool ok = buf != nullptr && readAll(fd, buf, static_cast<size_t>(st.st_size));
    close(fd);
    if (!ok) {
        free(buf);
        warn("cannot read hermessim-guard.dex");
        return nullptr;
    }
    *size = static_cast<jsize>(st.st_size);
    return buf;
}

// JNI steps in order: after the first Java exception, which it clears and logs, every later step reports failure.
// A JNI call made with an exception pending would abort the process.
class Jni {
public:
    explicit Jni(JNIEnv *env) : env_(env) {}
    JNIEnv *operator->() const { return env_; }

    bool ok(const char *step) {
        if (failed_) return false;
        if (!env_->ExceptionCheck()) return true;
        env_->ExceptionClear();
        failed_ = true;
        warn(step);
        return false;
    }

private:
    JNIEnv *env_;
    bool failed_ = false;
};

// The dex bytes in a ByteBuffer over a Java array, so that they outlive this library.
jobject dexBuffer(Jni &j, const char *dex, jsize size) {
    jbyteArray bytes = j->NewByteArray(size);
    if (!j.ok("NewByteArray threw")) return nullptr;
    j->SetByteArrayRegion(bytes, 0, size, reinterpret_cast<const jbyte *>(dex));
    if (!j.ok("SetByteArrayRegion threw")) return nullptr;
    jclass byteBuffer = j->FindClass("java/nio/ByteBuffer");
    if (!j.ok("no ByteBuffer")) return nullptr;
    jmethodID wrap = j->GetStaticMethodID(byteBuffer, "wrap", "([B)Ljava/nio/ByteBuffer;");
    if (!j.ok("no ByteBuffer.wrap")) return nullptr;
    jobject buffer = j->CallStaticObjectMethod(byteBuffer, wrap, bytes);
    return j.ok("ByteBuffer.wrap threw") ? buffer : nullptr;
}

// A class loader for the dex whose parent sees the framework classes.
jobject dexLoader(Jni &j, jobject buffer) {
    jclass classLoader = j->FindClass("java/lang/ClassLoader");
    if (!j.ok("no ClassLoader")) return nullptr;
    jmethodID system = j->GetStaticMethodID(classLoader, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
    if (!j.ok("no getSystemClassLoader")) return nullptr;
    jobject parent = j->CallStaticObjectMethod(classLoader, system);
    if (!j.ok("getSystemClassLoader threw")) return nullptr;
    jclass dexClassLoader = j->FindClass("dalvik/system/InMemoryDexClassLoader");
    if (!j.ok("no InMemoryDexClassLoader")) return nullptr;
    jmethodID init = j->GetMethodID(dexClassLoader, "<init>", "(Ljava/nio/ByteBuffer;Ljava/lang/ClassLoader;)V");
    if (!j.ok("no InMemoryDexClassLoader constructor")) return nullptr;
    jobject loader = j->NewObject(dexClassLoader, init, buffer, parent);
    return j.ok("the dex did not load") ? loader : nullptr;
}

// WakeGuard.start(): starts the guard's own thread and returns at once.
void startGuard(Jni &j, jobject loader) {
    jclass classLoader = j->FindClass("java/lang/ClassLoader");
    if (!j.ok("no ClassLoader")) return;
    jmethodID loadClass = j->GetMethodID(classLoader, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    if (!j.ok("no ClassLoader.loadClass")) return;
    jstring name = j->NewStringUTF(kEntry);
    if (!j.ok("NewStringUTF threw")) return;
    auto guard = static_cast<jclass>(j->CallObjectMethod(loader, loadClass, name));
    if (!j.ok("WakeGuard did not load")) return;
    jmethodID start = j->GetStaticMethodID(guard, "start", "()V");
    if (!j.ok("no WakeGuard.start")) return;
    j->CallStaticVoidMethod(guard, start);
    j.ok("WakeGuard.start threw");
}

class Guard : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override {
        api_ = api;
        env_ = env;
    }

    void preAppSpecialize(zygisk::AppSpecializeArgs *) override { api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY); }

    // Still with zygote's rights: the only moment the module directory can be read.
    void preServerSpecialize(zygisk::ServerSpecializeArgs *) override {
        int dir = api_->getModuleDir();
        if (dir < 0) {
            warn("no module directory");
            return;
        }
        dex_ = readDex(dir, &size_);
        close(dir);
    }

    void postServerSpecialize(const zygisk::ServerSpecializeArgs *) override {
        if (dex_ != nullptr) start();
        free(dex_);
        dex_ = nullptr;
        api_->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
    }

private:
    void start() {
        Jni j(env_);
        jobject buffer = dexBuffer(j, dex_, size_);
        jobject loader = buffer != nullptr ? dexLoader(j, buffer) : nullptr;
        if (loader != nullptr) startGuard(j, loader);
    }

    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
    char *dex_ = nullptr;
    jsize size_ = 0;
};

}  // namespace

REGISTER_ZYGISK_MODULE(Guard)
