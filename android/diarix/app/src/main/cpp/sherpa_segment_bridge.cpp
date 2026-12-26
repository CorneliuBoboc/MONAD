#include <jni.h>

#include <cstdint>
#include <dlfcn.h>

struct SherpaOnnxOfflineStream;

using GetResultJson = const char *(*)(const SherpaOnnxOfflineStream *);
using DestroyResultJson = void (*)(const char *);

struct OfflineStreamView {
  void *implementation;
};

static_assert(sizeof(OfflineStreamView) == sizeof(void *));

static void throwIOException(JNIEnv *env, const char *message) {
  jclass exceptionClass = env->FindClass("java/io/IOException");
  if (exceptionClass != nullptr) {
    env->ThrowNew(exceptionClass, message);
  }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_monad_diarix_SherpaSegmentBridge_nativeResultJson(
    JNIEnv *env, jclass, jobject streamObject) {
  jclass streamClass = env->GetObjectClass(streamObject);
  jmethodID getPointer = env->GetMethodID(streamClass, "getPtr", "()J");
  if (getPointer == nullptr) {
    return nullptr;
  }
  jlong pointer = env->CallLongMethod(streamObject, getPointer);
  if (env->ExceptionCheck()) {
    return nullptr;
  }

  static void *apiHandle = dlopen("libsherpa-onnx-c-api.so", RTLD_NOW);
  if (apiHandle == nullptr) {
    throwIOException(env, "Could not load the sherpa-onnx C API.");
    return nullptr;
  }

  auto getResultJson = reinterpret_cast<GetResultJson>(
      dlsym(apiHandle, "SherpaOnnxGetOfflineStreamResultAsJson"));
  auto destroyResultJson = reinterpret_cast<DestroyResultJson>(
      dlsym(apiHandle, "SherpaOnnxDestroyOfflineStreamResultJson"));
  if (getResultJson == nullptr || destroyResultJson == nullptr) {
    throwIOException(env, "The sherpa-onnx C API does not expose result JSON.");
    return nullptr;
  }

  // sherpa-onnx 2.0.4's opaque C stream handle starts with a unique_ptr to
  // this same OfflineStream. The view is non-owning and is used only to read
  // the result through the pinned C API.
  OfflineStreamView view{
      reinterpret_cast<void *>(static_cast<intptr_t>(pointer))};
  auto *apiStream = reinterpret_cast<const SherpaOnnxOfflineStream *>(&view);
  const char *json = getResultJson(apiStream);
  if (json == nullptr) {
    throwIOException(env, "sherpa-onnx returned no transcription result.");
    return nullptr;
  }

  jstring result = env->NewStringUTF(json);
  destroyResultJson(json);
  return result;
}
