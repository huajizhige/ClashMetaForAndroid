#include "jni_helper.h"

#include <malloc.h>
#include <stdint.h>
#include <string.h>

static JavaVM *global_vm;

static jclass c_string;
static jclass c_oom;
static jmethodID m_new_string;
static jmethodID m_get_bytes;

void initialize_jni(JavaVM *vm, JNIEnv *env) {
    global_vm = vm;

    c_string = (jclass) new_global(find_class("java/lang/String"));
    jclass _c_oom = find_class("java/lang/OutOfMemoryError");
    if (_c_oom != NULL) {
        c_oom = (jclass) new_global(_c_oom);
        (*env)->DeleteLocalRef(env, _c_oom);
    } else if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
    m_new_string = find_method(c_string, "<init>", "([B)V");
    m_get_bytes = find_method(c_string, "getBytes", "()[B");
}

JavaVM *global_java_vm() {
    return global_vm;
}

char *jni_get_string(JNIEnv *env, jstring str) {
    jbyteArray array = (*env)->CallObjectMethod(env, str, m_get_bytes);
    if (array == NULL || (*env)->ExceptionCheck(env)) {
        if (array != NULL)
            (*env)->DeleteLocalRef(env, array);
        return NULL;
    }

    jsize length = (*env)->GetArrayLength(env, array);

    char *content = (char *) malloc((size_t) length + 1);
    if (content == NULL) {
        (*env)->DeleteLocalRef(env, array);
        if (c_oom != NULL) {
            (*env)->ThrowNew(env, c_oom, "Failed to allocate native string buffer");
        }
        return NULL;
    }

    (*env)->GetByteArrayRegion(env, array, 0, length, (jbyte *) content);
    (*env)->DeleteLocalRef(env, array);

    content[length] = 0;

    return content;
}

jstring jni_new_string(JNIEnv *env, const char *str) {
    size_t raw_length = strlen(str);
    jsize length = raw_length > (size_t) INT32_MAX ? INT32_MAX : (jsize) raw_length;
    jbyteArray array = (*env)->NewByteArray(env, length);
    if (array == NULL || (*env)->ExceptionCheck(env)) {
        if (array != NULL)
            (*env)->DeleteLocalRef(env, array);
        return NULL;
    }

    (*env)->SetByteArrayRegion(env, array, 0, length, (const jbyte *) str);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->DeleteLocalRef(env, array);
        return NULL;
    }

    jstring result = (jstring) (*env)->NewObject(env, c_string, m_new_string, array);
    (*env)->DeleteLocalRef(env, array);

    return result;
}

int jni_catch_exception(JNIEnv *env) {
    int result = (*env)->ExceptionCheck(env);

    if (result) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }

    return result;
}

void jni_attach_thread(struct _scoped_jni *jni) {
    JavaVM *vm = global_java_vm();

    if ((*vm)->GetEnv(vm, (void **) &jni->env, JNI_VERSION_1_6) == JNI_OK) {
        jni->require_release = 0;
        return;
    }

    if ((*vm)->AttachCurrentThread(vm, &jni->env, NULL) != JNI_OK) {
        abort();
    }

    jni->require_release = 1;
}

void jni_detach_thread(struct _scoped_jni *jni) {
    JavaVM *vm = global_java_vm();

    if (jni->require_release) {
        (*vm)->DetachCurrentThread(vm);
    }
}

void release_string(char **str) {
    free(*str);
}
