#ifndef LIVEBARD_JNI_COMPAT_H
#define LIVEBARD_JNI_COMPAT_H

#include <cstdint>
#include <cstddef>
#include <cstring>
#include <cstdlib>

#define JNIEXPORT __attribute__((visibility("default")))
#define JNICALL

typedef uint8_t jboolean;
typedef int8_t jbyte;
typedef uint16_t jchar;
typedef int16_t jshort;
typedef int32_t jint;
typedef int64_t jlong;
typedef float jfloat;
typedef double jdouble;
typedef jint jsize;

struct _jobject {};
typedef _jobject* jobject;
typedef jobject jclass;
typedef jobject jstring;
typedef jobject jarray;

struct HostFloatArray : public _jobject {
    const float* data;
    jsize length;
};
typedef HostFloatArray* jfloatArray;

struct HostDirectBuffer : public _jobject {
    void* address;
    jlong capacity;
};

#define JNI_FALSE 0
#define JNI_TRUE 1

struct JNIEnv {
    const char* GetStringUTFChars(jstring str, jboolean* isCopy) {
        if (isCopy) *isCopy = JNI_FALSE;
        return reinterpret_cast<const char*>(str);
    }
    void ReleaseStringUTFChars(jstring /*str*/, const char* /*chars*/) {}
    jstring NewStringUTF(const char* utf) {
        if (!utf) return nullptr;
        char* copy = strdup(utf);
        return reinterpret_cast<jstring>(copy);
    }
    jsize GetArrayLength(jarray array) {
        if (!array) return 0;
        return static_cast<jfloatArray>(array)->length;
    }
    jfloat* GetFloatArrayElements(jfloatArray array, jboolean* isCopy) {
        if (isCopy) *isCopy = JNI_FALSE;
        if (!array) return nullptr;
        return const_cast<jfloat*>(array->data);
    }
    void ReleaseFloatArrayElements(jfloatArray /*array*/, jfloat* /*elems*/, jint /*mode*/) {}
    void* GetDirectBufferAddress(jobject buf) {
        if (!buf) return nullptr;
        return static_cast<HostDirectBuffer*>(buf)->address;
    }
    jlong GetDirectBufferCapacity(jobject buf) {
        if (!buf) return -1;
        return static_cast<HostDirectBuffer*>(buf)->capacity;
    }
};

#endif // LIVEBARD_JNI_COMPAT_H
