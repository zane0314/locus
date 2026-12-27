#ifndef EXTRA_JNI_BRIDGE_H
#define EXTRA_JNI_BRIDGE_H

#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

extern char* ExtraVersion(char* kind);
extern char* ExtraValidate(char* kind, char* config);
extern char* ExtraStart(char* kind, char* config);
extern char* ExtraStop(void);
extern void ExtraFree(char* p);

static JavaVM* g_vm = NULL;
static pthread_key_t g_jni_env_key;
static pthread_once_t g_jni_key_once = PTHREAD_ONCE_INIT;
static int g_jni_key_ready = 0;
static pthread_mutex_t g_protect_mu = PTHREAD_MUTEX_INITIALIZER;
static jobject g_protector = NULL;
static jmethodID g_protect_method = NULL;

static void extra_detach_thread_jni_env(void* val) {
	JavaVM* vm = (JavaVM*)val;
	if (vm == NULL) {
		return;
	}
	JNIEnv* env = NULL;
	if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) == JNI_OK) {
		(*vm)->DetachCurrentThread(vm);
	}
}

static void extra_init_jni_tls_key(void) {
	if (pthread_key_create(&g_jni_env_key, extra_detach_thread_jni_env) == 0) {
		g_jni_key_ready = 1;
	}
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
	(void)reserved;
	__atomic_store_n(&g_vm, vm, __ATOMIC_RELEASE);
	pthread_once(&g_jni_key_once, extra_init_jni_tls_key);
	return JNI_VERSION_1_6;
}

static void clear_protector(JNIEnv* env) {
	pthread_mutex_lock(&g_protect_mu);
	if (g_protector != NULL) {
		(*env)->DeleteGlobalRef(env, g_protector);
		g_protector = NULL;
	}
	g_protect_method = NULL;
	pthread_mutex_unlock(&g_protect_mu);
}

static char* copy_jbyte_array(JNIEnv* env, jbyteArray arr) {
	if (arr == NULL) {
		return NULL;
	}
	jsize len = (*env)->GetArrayLength(env, arr);
	char* buf = (char*)malloc((size_t)len + 1);
	if (buf == NULL) {
		return NULL;
	}
	if (len > 0) {
		(*env)->GetByteArrayRegion(env, arr, 0, len, (jbyte*)buf);
		if ((*env)->ExceptionCheck(env)) {
			free(buf);
			return NULL;
		}
	}
	buf[len] = '\0';
	return buf;
}

static jbyteArray to_jbyte_array_const(JNIEnv* env, const char* str) {
	size_t len = str != NULL ? strlen(str) : 0;
	jbyteArray out = (*env)->NewByteArray(env, (jsize)len);
	if (out != NULL && len > 0) {
		(*env)->SetByteArrayRegion(env, out, 0, (jsize)len, (const jbyte*)str);
	}
	return out;
}

static jbyteArray to_jbyte_array(JNIEnv* env, char* str) {
	jbyteArray out = to_jbyte_array_const(env, str);
	if (str != NULL) {
		ExtraFree(str);
	}
	return out;
}

int extra_protect(int fd) {
	JavaVM* vm = __atomic_load_n(&g_vm, __ATOMIC_ACQUIRE);
	if (vm == NULL) {
		return 0;
	}
	JNIEnv* env = NULL;
	jint status = (*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6);
	int need_detach = 0;
	if (status == JNI_EDETACHED) {
		pthread_once(&g_jni_key_once, extra_init_jni_tls_key);
		if ((*vm)->AttachCurrentThreadAsDaemon(vm, &env, NULL) != JNI_OK || env == NULL) {
			return 0;
		}
		if (g_jni_key_ready && pthread_setspecific(g_jni_env_key, (void*)vm) == 0) {
			need_detach = 0;
		} else {
			need_detach = 1;
		}
	} else if (status != JNI_OK) {
		return 0;
	}

	if ((*env)->PushLocalFrame(env, 8) != JNI_OK) {
		if ((*env)->ExceptionCheck(env)) {
			(*env)->ExceptionClear(env);
		}
		if (need_detach) {
			(*vm)->DetachCurrentThread(vm);
		}
		return 0;
	}

	pthread_mutex_lock(&g_protect_mu);
	jobject local_ref = g_protector != NULL ? (*env)->NewLocalRef(env, g_protector) : NULL;
	jmethodID method = g_protect_method;
	pthread_mutex_unlock(&g_protect_mu);

	int ok = 0;
	if (local_ref != NULL && method != NULL) {
		jboolean res = (*env)->CallBooleanMethod(env, local_ref, method, (jint)fd);
		ok = (res == JNI_TRUE) ? 1 : 0;
		if ((*env)->ExceptionCheck(env)) {
			(*env)->ExceptionClear(env);
			ok = 0;
		}
	} else {
		if ((*env)->ExceptionCheck(env)) {
			(*env)->ExceptionClear(env);
		}
	}

	(*env)->PopLocalFrame(env, NULL);
	if (need_detach) {
		(*vm)->DetachCurrentThread(vm);
	}
	return ok;
}

static jbyteArray bridge_version(JNIEnv* env, jbyteArray kind) {
	char* k = copy_jbyte_array(env, kind);
	if (k == NULL) {
		return to_jbyte_array_const(env, "");
	}
	char* res = ExtraVersion(k);
	free(k);
	return to_jbyte_array(env, res);
}

static jbyteArray bridge_validate(JNIEnv* env, jbyteArray kind, jbyteArray config) {
	char* k = copy_jbyte_array(env, kind);
	char* c = copy_jbyte_array(env, config);
	if (k == NULL || c == NULL) {
		free(k);
		free(c);
		return to_jbyte_array_const(env, "invalid native validate arguments");
	}
	char* res = ExtraValidate(k, c);
	free(k);
	free(c);
	return to_jbyte_array(env, res);
}

static jbyteArray bridge_start(JNIEnv* env, jbyteArray kind, jbyteArray config, jobject protector) {
	clear_protector(env);
	if (protector != NULL) {
		jclass pcls = (*env)->GetObjectClass(env, protector);
		if (pcls == NULL) {
			return to_jbyte_array_const(env, "missing socket protector class");
		}
		jmethodID mid = (*env)->GetMethodID(env, pcls, "protect", "(I)Z");
		(*env)->DeleteLocalRef(env, pcls);
		if (mid == NULL) {
			return to_jbyte_array_const(env, "missing protect(I)Z method");
		}
		jobject gref = (*env)->NewGlobalRef(env, protector);
		if (gref == NULL) {
			return to_jbyte_array_const(env, "failed to retain socket protector");
		}
		pthread_mutex_lock(&g_protect_mu);
		g_protector = gref;
		g_protect_method = mid;
		pthread_mutex_unlock(&g_protect_mu);
	}

	char* k = copy_jbyte_array(env, kind);
	char* c = copy_jbyte_array(env, config);
	if (k == NULL || c == NULL) {
		free(k);
		free(c);
		clear_protector(env);
		return to_jbyte_array_const(env, "invalid native start arguments");
	}
	char* res = ExtraStart(k, c);
	free(k);
	free(c);
	if (res == NULL || res[0] != '\0') {
		clear_protector(env);
	}
	return to_jbyte_array(env, res);
}

static jbyteArray bridge_stop(JNIEnv* env) {
	char* res = ExtraStop();
	clear_protector(env);
	return to_jbyte_array(env, res);
}

#define EXTRA_DEFINE_JNI_EXPORTS(CLASS_NAME)                                                         \
	JNIEXPORT jbyteArray JNICALL                                                                     \
	Java_com_zane_zanebox_core_##CLASS_NAME##_nativeVersion(JNIEnv* env, jclass cls, jbyteArray k) { \
		(void)cls;                                                                                   \
		return bridge_version(env, k);                                                               \
	}                                                                                                \
	JNIEXPORT jbyteArray JNICALL                                                                     \
	Java_com_zane_zanebox_core_##CLASS_NAME##_nativeValidate(                                        \
		JNIEnv* env, jclass cls, jbyteArray k, jbyteArray c) {                                       \
		(void)cls;                                                                                   \
		return bridge_validate(env, k, c);                                                           \
	}                                                                                                \
	JNIEXPORT jbyteArray JNICALL                                                                     \
	Java_com_zane_zanebox_core_##CLASS_NAME##_nativeStart(                                           \
		JNIEnv* env, jclass cls, jbyteArray k, jbyteArray c, jobject p) {                            \
		(void)cls;                                                                                   \
		return bridge_start(env, k, c, p);                                                           \
	}                                                                                                \
	JNIEXPORT jbyteArray JNICALL                                                                     \
	Java_com_zane_zanebox_core_##CLASS_NAME##_nativeStop(JNIEnv* env, jclass cls) {                  \
		(void)cls;                                                                                   \
		return bridge_stop(env);                                                                     \
	}

#endif
