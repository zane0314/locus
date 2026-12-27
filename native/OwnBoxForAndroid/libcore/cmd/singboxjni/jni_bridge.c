#include "jni_bridge.h"
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

// Go exports
extern int SBAbiVersion(void);
extern char* SBVersion(void);
extern char* SBInitPlatform(char* process, char* cachePath, char* internalAssets, char* externalAssets, int maxLogSizeKb, int logEnable);
extern void SBSetNetworkChangeResetConnections(int enable);
extern void SBResetAllConnections(int system);
extern void SBUpdateDefaultInterface(int64_t monitorId, char* name, int index);
extern char* SBBoxCreate(char* config, int isTest);
extern void SBBoxSetV2rayStats(int64_t handle, char* tags);
extern void SBBoxSetAsMain(int64_t handle);
extern char* SBBoxStart(int64_t handle);
extern char* SBBoxClose(int64_t handle);
extern void SBBoxRelease(int64_t handle);
extern int64_t SBBoxQueryStats(int64_t handle, char* tag, char* direction);
extern int SBBoxSelectOutbound(int64_t handle, char* tag);
extern int SBBoxSelectGroupOutbound(int64_t handle, char* groupTag, char* tag);
extern char* SBBoxApplyUrlTestResults(int64_t handle, char* groupTag, char* resultsTsv, int isAuto);
extern void SBBoxUrlTestTouch(int64_t handle, char* groupTag);
extern int64_t SBBoxUrlTestDueIn(int64_t handle, char* groupTag);
extern int SBBoxUrlTestInFlight(int64_t handle, char* groupTag);
extern int SBBoxUrlTestIfDue(int64_t handle, char* groupTag, int64_t idleLimitMs);
extern char* SBBoxUrlTestRoundInfo(int64_t handle, char* groupTag);
extern void SBBoxSleep(int64_t handle);
extern void SBBoxWake(int64_t handle);
extern char* SBUrlTestSingle(int64_t handle, char* url, int timeoutMs);
extern char* SBUrlTestDetail(int64_t handle, char* url, int timeoutMs);
extern char* SBSpeedTestCreate(char* profileKey, char* config, char* mode, int timeoutMs, char* serverList, char* fallbackList, char* downloadUrl);
extern char* SBSpeedTestStart(int64_t handle);
extern char* SBSpeedTestResult(int64_t handle);
extern void SBSpeedTestCancel(int64_t handle);
extern void SBSpeedTestClose(int64_t handle);
extern char* SBStunTest(char* server);
extern char* SBHttpGetViaBox(char* url, int timeoutMs);
extern int64_t SBSubDnsCreate(char* protectPath);
extern char* SBSubDnsLookup(int64_t handle, char* serverJson, char* domain, char* strategy);
extern void SBSubDnsCancel(int64_t handle);
extern void SBFree(char* p);

static JavaVM* g_vm = NULL;
static pthread_key_t g_jni_env_key;
static pthread_once_t g_jni_key_once = PTHREAD_ONCE_INIT;
static int g_jni_key_ready = 0;
static pthread_mutex_t g_bridge_mu = PTHREAD_MUTEX_INITIALIZER;
static jobject g_bridge = NULL;
static jmethodID m_protect_fd = NULL;
static jmethodID m_open_tun = NULL;
static jmethodID m_use_procfs = NULL;
static jmethodID m_find_owner = NULL;
static jmethodID m_pkg_by_uid = NULL;
static jmethodID m_uid_by_pkg = NULL;
static jmethodID m_wifi_state = NULL;
static jmethodID m_use_official = NULL;
static jmethodID m_on_selected = NULL;
static jmethodID m_start_mon = NULL;
static jmethodID m_close_mon = NULL;
static jmethodID m_get_ifaces = NULL;
static jmethodID m_dns_raw = NULL;
static jmethodID m_dns_net_handle = NULL;
static jmethodID m_dns_lookup = NULL;
static jmethodID m_sub_dns_protect = NULL;

static void detach_thread_jni_env(void* val) {
    JavaVM* vm = (JavaVM*)val;
    if (vm == NULL) return;
    JNIEnv* env = NULL;
    if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) == JNI_OK) {
        (*vm)->DetachCurrentThread(vm);
    }
}

static void init_jni_tls_key(void) {
    if (pthread_key_create(&g_jni_env_key, detach_thread_jni_env) == 0) {
        g_jni_key_ready = 1;
    }
}

static void capture_vm(JNIEnv* env) {
    if (__atomic_load_n(&g_vm, __ATOMIC_ACQUIRE) == NULL && env != NULL) {
        JavaVM* vm = NULL;
        if ((*env)->GetJavaVM(env, &vm) == JNI_OK && vm != NULL) {
            __atomic_store_n(&g_vm, vm, __ATOMIC_RELEASE);
        }
    }
    pthread_once(&g_jni_key_once, init_jni_tls_key);
}

static JNIEnv* attach_env(int* need_detach) {
    *need_detach = 0;
    JavaVM* vm = __atomic_load_n(&g_vm, __ATOMIC_ACQUIRE);
    if (vm == NULL) return NULL;
    JNIEnv* env = NULL;
    jint st = (*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) {
        pthread_once(&g_jni_key_once, init_jni_tls_key);
        if ((*vm)->AttachCurrentThreadAsDaemon(vm, &env, NULL) != JNI_OK || env == NULL) {
            return NULL;
        }
        // Keep native Go OS threads attached for their lifetime; pthread destructor detaches on thread exit.
        if (g_jni_key_ready && pthread_setspecific(g_jni_env_key, (void*)vm) == 0) {
            *need_detach = 0;
        } else {
            *need_detach = 1;
        }
    } else if (st != JNI_OK) {
        return NULL;
    }
    return env;
}

static void detach_env(int need_detach) {
    if (need_detach) {
        JavaVM* vm = __atomic_load_n(&g_vm, __ATOMIC_ACQUIRE);
        if (vm != NULL) {
            (*vm)->DetachCurrentThread(vm);
        }
    }
}

typedef struct {
    JNIEnv* env;
    int need_detach;
    int has_frame;
} jni_scope_t;

static int jni_scope_enter(jni_scope_t* scope) {
    scope->env = NULL;
    scope->need_detach = 0;
    scope->has_frame = 0;
    JNIEnv* env = attach_env(&scope->need_detach);
    if (env == NULL) return 0;
    // Bound local references per callback so persistently attached threads never overflow the JNI local ref table.
    if ((*env)->PushLocalFrame(env, 16) != JNI_OK) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        detach_env(scope->need_detach);
        scope->need_detach = 0;
        return 0;
    }
    scope->env = env;
    scope->has_frame = 1;
    return 1;
}

static void jni_scope_leave(jni_scope_t* scope) {
    if (scope->env != NULL && scope->has_frame) {
        (*scope->env)->PopLocalFrame(scope->env, NULL);
        scope->has_frame = 0;
    }
    detach_env(scope->need_detach);
    scope->env = NULL;
    scope->need_detach = 0;
}

static char* copy_jbyte_array(JNIEnv* env, jbyteArray arr) {
    if (arr == NULL) return strdup("");
    jsize len = (*env)->GetArrayLength(env, arr);
    char* buf = (char*)malloc((size_t)len + 1);
    if (buf == NULL) return NULL;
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

static jbyteArray to_jbyte_array_free(JNIEnv* env, char* str) {
    jbyteArray out = to_jbyte_array_const(env, str);
    if (str != NULL) SBFree(str);
    return out;
}

static char* capture_exception(JNIEnv* env) {
    if (!(*env)->ExceptionCheck(env)) return NULL;
    jthrowable exc = (*env)->ExceptionOccurred(env);
    (*env)->ExceptionClear(env);
    if (exc == NULL) return strdup("JNI exception");
    jclass cls = (*env)->GetObjectClass(env, exc);
    jmethodID getMsg = cls ? (*env)->GetMethodID(env, cls, "getMessage", "()Ljava/lang/String;") : NULL;
    jstring jmsg = getMsg ? (jstring)(*env)->CallObjectMethod(env, exc, getMsg) : NULL;
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    char* out = NULL;
    if (jmsg != NULL) {
        const char* utf = (*env)->GetStringUTFChars(env, jmsg, NULL);
        if (utf != NULL) {
            out = strdup(utf);
            (*env)->ReleaseStringUTFChars(env, jmsg, utf);
        }
        (*env)->DeleteLocalRef(env, jmsg);
    }
    if (cls) (*env)->DeleteLocalRef(env, cls);
    (*env)->DeleteLocalRef(env, exc);
    return out ? out : strdup("JNI exception");
}

static jobject get_bridge_local(JNIEnv* env) {
    pthread_mutex_lock(&g_bridge_mu);
    jobject ref = g_bridge ? (*env)->NewLocalRef(env, g_bridge) : NULL;
    pthread_mutex_unlock(&g_bridge_mu);
    return ref;
}

// --- Callback implementations from Go -> Kotlin ---

int sb_cb_protect_fd(int fd, char** err_out) {
    *err_out = NULL;
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) { *err_out = strdup("JVM not attached"); return -1; }
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    if (!bridge || !m_protect_fd) {
        jni_scope_leave(&scope);
        *err_out = strdup("platform bridge not initialized");
        return -1;
    }
    (*env)->CallVoidMethod(env, bridge, m_protect_fd, (jint)fd);
    *err_out = capture_exception(env);
    jni_scope_leave(&scope);
    return *err_out == NULL ? 0 : -1;
}

int sb_cb_open_tun(const char* tun_opts, const char* plat_opts, char** err_out) {
    *err_out = NULL;
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) { *err_out = strdup("JVM not attached"); return -1; }
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    if (!bridge || !m_open_tun) {
        jni_scope_leave(&scope);
        *err_out = strdup("platform bridge not initialized");
        return -1;
    }
    jbyteArray a1 = to_jbyte_array_const(env, tun_opts);
    jbyteArray a2 = to_jbyte_array_const(env, plat_opts);
    jint fd = -1;
    if (a1 != NULL && a2 != NULL) {
        fd = (*env)->CallIntMethod(env, bridge, m_open_tun, a1, a2);
    }
    *err_out = capture_exception(env);
    if (*err_out == NULL && (a1 == NULL || a2 == NULL)) {
        *err_out = strdup("failed to allocate openTun byte arrays");
    }
    jni_scope_leave(&scope);
    return *err_out == NULL ? (int)fd : -1;
}

int sb_cb_use_procfs(void) {
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) return 0;
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    int res = 0;
    if (bridge && m_use_procfs) {
        res = (*env)->CallBooleanMethod(env, bridge, m_use_procfs) == JNI_TRUE ? 1 : 0;
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    jni_scope_leave(&scope);
    return res;
}

int sb_cb_find_connection_owner(int proto, const char* src_addr, int src_port, const char* dst_addr, int dst_port, char** err_out) {
    *err_out = NULL;
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) { *err_out = strdup("JVM not attached"); return -1; }
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    if (!bridge || !m_find_owner) {
        jni_scope_leave(&scope);
        return -1;
    }
    jbyteArray s = to_jbyte_array_const(env, src_addr);
    jbyteArray d = to_jbyte_array_const(env, dst_addr);
    jint uid = -1;
    if (s != NULL && d != NULL) {
        uid = (*env)->CallIntMethod(env, bridge, m_find_owner, (jint)proto, s, (jint)src_port, d, (jint)dst_port);
    }
    *err_out = capture_exception(env);
    if (*err_out == NULL && (s == NULL || d == NULL)) {
        *err_out = strdup("failed to allocate findConnectionOwner byte arrays");
    }
    jni_scope_leave(&scope);
    return *err_out == NULL ? (int)uid : -1;
}

char* sb_cb_package_name_by_uid(int uid, char** err_out) {
    *err_out = NULL;
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) { *err_out = strdup("JVM not attached"); return NULL; }
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    if (!bridge || !m_pkg_by_uid) {
        jni_scope_leave(&scope);
        return strdup("");
    }
    jbyteArray arr = (jbyteArray)(*env)->CallObjectMethod(env, bridge, m_pkg_by_uid, (jint)uid);
    *err_out = capture_exception(env);
    char* out = (*err_out == NULL && arr != NULL) ? copy_jbyte_array(env, arr) : NULL;
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    jni_scope_leave(&scope);
    return out ? out : strdup("");
}

int sb_cb_uid_by_package_name(const char* pkg, char** err_out) {
    *err_out = NULL;
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) { *err_out = strdup("JVM not attached"); return -1; }
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    if (!bridge || !m_uid_by_pkg) {
        jni_scope_leave(&scope);
        *err_out = strdup("platform bridge not initialized");
        return -1;
    }
    jbyteArray p = to_jbyte_array_const(env, pkg);
    jint uid = -1;
    if (p != NULL) {
        uid = (*env)->CallIntMethod(env, bridge, m_uid_by_pkg, p);
    }
    *err_out = capture_exception(env);
    if (*err_out == NULL && p == NULL) {
        *err_out = strdup("failed to allocate uidByPackageName byte array");
    }
    jni_scope_leave(&scope);
    return *err_out == NULL ? (int)uid : -1;
}

char* sb_cb_wifi_state(void) {
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) return strdup(",");
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    char* out = NULL;
    if (bridge && m_wifi_state) {
        jbyteArray arr = (jbyteArray)(*env)->CallObjectMethod(env, bridge, m_wifi_state);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        else if (arr != NULL) out = copy_jbyte_array(env, arr);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    jni_scope_leave(&scope);
    return out ? out : strdup(",");
}

int sb_cb_use_official_assets(void) {
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) return 0;
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    int res = 0;
    if (bridge && m_use_official) {
        res = (*env)->CallBooleanMethod(env, bridge, m_use_official) == JNI_TRUE ? 1 : 0;
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    jni_scope_leave(&scope);
    return res;
}

void sb_cb_on_proxy_selected(const char* selector_tag, const char* tag) {
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) return;
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    if (bridge && m_on_selected) {
        jbyteArray s = to_jbyte_array_const(env, selector_tag);
        jbyteArray t = to_jbyte_array_const(env, tag);
        if (s != NULL && t != NULL) {
            (*env)->CallVoidMethod(env, bridge, m_on_selected, s, t);
        }
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    jni_scope_leave(&scope);
}

int64_t sb_cb_start_default_interface_monitor(int64_t monitor_id, char** err_out) {
    *err_out = NULL;
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) { *err_out = strdup("JVM not attached"); return 0; }
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    if (!bridge || !m_start_mon) {
        jni_scope_leave(&scope);
        *err_out = strdup("platform bridge not initialized");
        return 0;
    }
    jlong tok = (*env)->CallLongMethod(env, bridge, m_start_mon, (jlong)monitor_id);
    *err_out = capture_exception(env);
    jni_scope_leave(&scope);
    return *err_out == NULL ? (int64_t)tok : 0;
}

void sb_cb_close_default_interface_monitor(int64_t token) {
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) return;
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    if (bridge && m_close_mon) {
        (*env)->CallVoidMethod(env, bridge, m_close_mon, (jlong)token);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    jni_scope_leave(&scope);
}

char* sb_cb_get_interfaces_json(char** err_out) {
    *err_out = NULL;
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) { *err_out = strdup("JVM not attached"); return NULL; }
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    if (!bridge || !m_get_ifaces) {
        jni_scope_leave(&scope);
        return strdup("[]");
    }
    jbyteArray arr = (jbyteArray)(*env)->CallObjectMethod(env, bridge, m_get_ifaces);
    *err_out = capture_exception(env);
    char* out = (*err_out == NULL && arr != NULL) ? copy_jbyte_array(env, arr) : NULL;
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    jni_scope_leave(&scope);
    return out ? out : strdup("[]");
}

int sb_cb_local_dns_raw(void) {
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) return 1;
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    int res = 1;
    if (bridge && m_dns_raw) {
        res = (*env)->CallBooleanMethod(env, bridge, m_dns_raw) == JNI_TRUE ? 1 : 0;
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    jni_scope_leave(&scope);
    return res;
}

int64_t sb_cb_local_dns_network_handle(void) {
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) return 0;
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    int64_t h = 0;
    if (bridge && m_dns_net_handle) {
        h = (int64_t)(*env)->CallLongMethod(env, bridge, m_dns_net_handle);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    jni_scope_leave(&scope);
    return h;
}

char* sb_cb_local_dns_lookup(const char* network, const char* domain, char** err_out) {
    *err_out = NULL;
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) { *err_out = strdup("JVM not attached"); return NULL; }
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    if (!bridge || !m_dns_lookup) {
        jni_scope_leave(&scope);
        *err_out = strdup("local dns bridge not initialized");
        return NULL;
    }
    jbyteArray n = to_jbyte_array_const(env, network);
    jbyteArray d = to_jbyte_array_const(env, domain);
    jbyteArray arr = NULL;
    if (n != NULL && d != NULL) {
        arr = (jbyteArray)(*env)->CallObjectMethod(env, bridge, m_dns_lookup, n, d);
    }
    *err_out = capture_exception(env);
    if (*err_out == NULL && (n == NULL || d == NULL)) {
        *err_out = strdup("failed to allocate localDnsLookup byte arrays");
    }
    char* out = (*err_out == NULL && arr != NULL) ? copy_jbyte_array(env, arr) : NULL;
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    jni_scope_leave(&scope);
    return out;
}

int sb_cb_sub_dns_protect(int64_t query_id, int fd, char** err_out) {
    *err_out = NULL;
    jni_scope_t scope;
    if (!jni_scope_enter(&scope)) return 0;
    JNIEnv* env = scope.env;
    jobject bridge = get_bridge_local(env);
    if (!bridge || !m_sub_dns_protect) {
        jni_scope_leave(&scope);
        return 0;
    }
    (*env)->CallVoidMethod(env, bridge, m_sub_dns_protect, (jlong)query_id, (jint)fd);
    *err_out = capture_exception(env);
    jni_scope_leave(&scope);
    return *err_out == NULL ? 0 : -1;
}

// --- JNI Exports for com.zane.zanebox.core.SingBoxNative ---

#define SB_JNI(ret, name) JNIEXPORT ret JNICALL Java_com_zane_zanebox_core_SingBoxNative_##name

SB_JNI(jint, nativeAbiVersion)(JNIEnv* env, jclass cls) {
    (void)env; (void)cls;
    return (jint)SBAbiVersion();
}

SB_JNI(jbyteArray, nativeVersion)(JNIEnv* env, jclass cls) {
    (void)cls;
    return to_jbyte_array_free(env, SBVersion());
}

SB_JNI(jbyteArray, nativeInitPlatform)(
    JNIEnv* env, jclass cls,
    jbyteArray process, jbyteArray cachePath, jbyteArray internalAssets, jbyteArray externalAssets,
    jint maxLogSizeKb, jboolean logEnable, jobject bridgeObj) {
    (void)cls;
    capture_vm(env);
    if (bridgeObj == NULL) {
        return to_jbyte_array_const(env, "missing SingBoxPlatformBridge");
    }
    jclass bcls = (*env)->GetObjectClass(env, bridgeObj);
    if (bcls == NULL) {
        return to_jbyte_array_const(env, "failed to inspect SingBoxPlatformBridge");
    }
    jmethodID f_protect = (*env)->GetMethodID(env, bcls, "protectFd", "(I)V");
    jmethodID f_open_tun = (*env)->GetMethodID(env, bcls, "openTun", "([B[B)I");
    jmethodID f_procfs = (*env)->GetMethodID(env, bcls, "useProcFS", "()Z");
    jmethodID f_owner = (*env)->GetMethodID(env, bcls, "findConnectionOwner", "(I[BI[BI)I");
    jmethodID f_pkg = (*env)->GetMethodID(env, bcls, "packageNameByUid", "(I)[B");
    jmethodID f_uid = (*env)->GetMethodID(env, bcls, "uidByPackageName", "([B)I");
    jmethodID f_wifi = (*env)->GetMethodID(env, bcls, "wifiState", "()[B");
    jmethodID f_official = (*env)->GetMethodID(env, bcls, "useOfficialAssets", "()Z");
    jmethodID f_sel = (*env)->GetMethodID(env, bcls, "onProxySelected", "([B[B)V");
    jmethodID f_smon = (*env)->GetMethodID(env, bcls, "startDefaultInterfaceMonitor", "(J)J");
    jmethodID f_cmon = (*env)->GetMethodID(env, bcls, "closeDefaultInterfaceMonitor", "(J)V");
    jmethodID f_ifaces = (*env)->GetMethodID(env, bcls, "getInterfacesJson", "()[B");
    jmethodID f_draw = (*env)->GetMethodID(env, bcls, "localDnsRaw", "()Z");
    jmethodID f_dnh = (*env)->GetMethodID(env, bcls, "localDnsNetworkHandle", "()J");
    jmethodID f_dlook = (*env)->GetMethodID(env, bcls, "localDnsLookup", "([B[B)[B");
    jmethodID f_subp = (*env)->GetMethodID(env, bcls, "subDnsProtect", "(JI)V");
    (*env)->DeleteLocalRef(env, bcls);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return to_jbyte_array_const(env, "SingBoxPlatformBridge missing required methods");
    }
    jobject gref = (*env)->NewGlobalRef(env, bridgeObj);
    if (gref == NULL) {
        return to_jbyte_array_const(env, "failed to create global ref for SingBoxPlatformBridge");
    }
    pthread_mutex_lock(&g_bridge_mu);
    if (g_bridge != NULL) (*env)->DeleteGlobalRef(env, g_bridge);
    g_bridge = gref;
    m_protect_fd = f_protect;
    m_open_tun = f_open_tun;
    m_use_procfs = f_procfs;
    m_find_owner = f_owner;
    m_pkg_by_uid = f_pkg;
    m_uid_by_pkg = f_uid;
    m_wifi_state = f_wifi;
    m_use_official = f_official;
    m_on_selected = f_sel;
    m_start_mon = f_smon;
    m_close_mon = f_cmon;
    m_get_ifaces = f_ifaces;
    m_dns_raw = f_draw;
    m_dns_net_handle = f_dnh;
    m_dns_lookup = f_dlook;
    m_sub_dns_protect = f_subp;
    pthread_mutex_unlock(&g_bridge_mu);

    char* c_proc = copy_jbyte_array(env, process);
    char* c_cache = copy_jbyte_array(env, cachePath);
    char* c_int = copy_jbyte_array(env, internalAssets);
    char* c_ext = copy_jbyte_array(env, externalAssets);
    char* res = SBInitPlatform(c_proc, c_cache, c_int, c_ext, (int)maxLogSizeKb, logEnable == JNI_TRUE ? 1 : 0);
    free(c_proc); free(c_cache); free(c_int); free(c_ext);
    return to_jbyte_array_free(env, res);
}

SB_JNI(void, nativeSetNetworkChangeResetConnections)(JNIEnv* env, jclass cls, jboolean enable) {
    (void)env; (void)cls;
    SBSetNetworkChangeResetConnections(enable == JNI_TRUE ? 1 : 0);
}

SB_JNI(void, nativeResetAllConnections)(JNIEnv* env, jclass cls, jboolean system) {
    (void)env; (void)cls;
    SBResetAllConnections(system == JNI_TRUE ? 1 : 0);
}

SB_JNI(void, nativeUpdateDefaultInterface)(JNIEnv* env, jclass cls, jlong monitorId, jbyteArray name, jint index) {
    (void)cls;
    char* c_name = copy_jbyte_array(env, name);
    SBUpdateDefaultInterface((int64_t)monitorId, c_name, (int)index);
    free(c_name);
}

SB_JNI(jbyteArray, nativeBoxCreate)(JNIEnv* env, jclass cls, jbyteArray config, jboolean isTest) {
    (void)cls;
    char* c_cfg = copy_jbyte_array(env, config);
    char* res = SBBoxCreate(c_cfg, isTest == JNI_TRUE ? 1 : 0);
    free(c_cfg);
    return to_jbyte_array_free(env, res);
}

SB_JNI(void, nativeBoxSetV2rayStats)(JNIEnv* env, jclass cls, jlong handle, jbyteArray tags) {
    (void)cls;
    char* c_tags = copy_jbyte_array(env, tags);
    SBBoxSetV2rayStats((int64_t)handle, c_tags);
    free(c_tags);
}

SB_JNI(void, nativeBoxSetAsMain)(JNIEnv* env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    SBBoxSetAsMain((int64_t)handle);
}

SB_JNI(jbyteArray, nativeBoxStart)(JNIEnv* env, jclass cls, jlong handle) {
    (void)cls;
    return to_jbyte_array_free(env, SBBoxStart((int64_t)handle));
}

SB_JNI(jbyteArray, nativeBoxClose)(JNIEnv* env, jclass cls, jlong handle) {
    (void)cls;
    return to_jbyte_array_free(env, SBBoxClose((int64_t)handle));
}

SB_JNI(void, nativeBoxRelease)(JNIEnv* env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    SBBoxRelease((int64_t)handle);
}

SB_JNI(jlong, nativeBoxQueryStats)(JNIEnv* env, jclass cls, jlong handle, jbyteArray tag, jbyteArray direction) {
    (void)cls;
    char* c_tag = copy_jbyte_array(env, tag);
    char* c_dir = copy_jbyte_array(env, direction);
    int64_t v = SBBoxQueryStats((int64_t)handle, c_tag, c_dir);
    free(c_tag); free(c_dir);
    return (jlong)v;
}

SB_JNI(jboolean, nativeBoxSelectOutbound)(JNIEnv* env, jclass cls, jlong handle, jbyteArray tag) {
    (void)cls;
    char* c_tag = copy_jbyte_array(env, tag);
    int ok = SBBoxSelectOutbound((int64_t)handle, c_tag);
    free(c_tag);
    return ok ? JNI_TRUE : JNI_FALSE;
}

SB_JNI(jboolean, nativeBoxSelectGroupOutbound)(JNIEnv* env, jclass cls, jlong handle, jbyteArray groupTag, jbyteArray tag) {
    (void)cls;
    char* c_grp = copy_jbyte_array(env, groupTag);
    char* c_tag = copy_jbyte_array(env, tag);
    int ok = SBBoxSelectGroupOutbound((int64_t)handle, c_grp, c_tag);
    free(c_grp); free(c_tag);
    return ok ? JNI_TRUE : JNI_FALSE;
}

SB_JNI(jbyteArray, nativeBoxApplyUrlTestResults)(JNIEnv* env, jclass cls, jlong handle, jbyteArray groupTag, jbyteArray resultsTsv, jboolean isAuto) {
    (void)cls;
    char* c_grp = copy_jbyte_array(env, groupTag);
    char* c_tsv = copy_jbyte_array(env, resultsTsv);
    char* res = SBBoxApplyUrlTestResults((int64_t)handle, c_grp, c_tsv, isAuto == JNI_TRUE ? 1 : 0);
    free(c_grp); free(c_tsv);
    return to_jbyte_array_free(env, res);
}

SB_JNI(void, nativeBoxUrlTestTouch)(JNIEnv* env, jclass cls, jlong handle, jbyteArray groupTag) {
    (void)cls;
    char* c_grp = copy_jbyte_array(env, groupTag);
    SBBoxUrlTestTouch((int64_t)handle, c_grp);
    free(c_grp);
}

SB_JNI(jlong, nativeBoxUrlTestDueIn)(JNIEnv* env, jclass cls, jlong handle, jbyteArray groupTag) {
    (void)cls;
    char* c_grp = copy_jbyte_array(env, groupTag);
    int64_t v = SBBoxUrlTestDueIn((int64_t)handle, c_grp);
    free(c_grp);
    return (jlong)v;
}

SB_JNI(jboolean, nativeBoxUrlTestInFlight)(JNIEnv* env, jclass cls, jlong handle, jbyteArray groupTag) {
    (void)cls;
    char* c_grp = copy_jbyte_array(env, groupTag);
    int v = SBBoxUrlTestInFlight((int64_t)handle, c_grp);
    free(c_grp);
    return v ? JNI_TRUE : JNI_FALSE;
}

SB_JNI(jboolean, nativeBoxUrlTestIfDue)(JNIEnv* env, jclass cls, jlong handle, jbyteArray groupTag, jlong idleLimitMs) {
    (void)cls;
    char* c_grp = copy_jbyte_array(env, groupTag);
    int v = SBBoxUrlTestIfDue((int64_t)handle, c_grp, (int64_t)idleLimitMs);
    free(c_grp);
    return v ? JNI_TRUE : JNI_FALSE;
}

SB_JNI(jbyteArray, nativeBoxUrlTestRoundInfo)(JNIEnv* env, jclass cls, jlong handle, jbyteArray groupTag) {
    (void)cls;
    char* c_grp = copy_jbyte_array(env, groupTag);
    char* res = SBBoxUrlTestRoundInfo((int64_t)handle, c_grp);
    free(c_grp);
    return to_jbyte_array_free(env, res);
}

SB_JNI(void, nativeBoxSleep)(JNIEnv* env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    SBBoxSleep((int64_t)handle);
}

SB_JNI(void, nativeBoxWake)(JNIEnv* env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    SBBoxWake((int64_t)handle);
}

SB_JNI(jbyteArray, nativeUrlTestSingle)(JNIEnv* env, jclass cls, jlong handle, jbyteArray url, jint timeoutMs) {
    (void)cls;
    char* c_url = copy_jbyte_array(env, url);
    char* res = SBUrlTestSingle((int64_t)handle, c_url, (int)timeoutMs);
    free(c_url);
    return to_jbyte_array_free(env, res);
}

SB_JNI(jbyteArray, nativeUrlTestDetail)(JNIEnv* env, jclass cls, jlong handle, jbyteArray url, jint timeoutMs) {
    (void)cls;
    char* c_url = copy_jbyte_array(env, url);
    char* res = SBUrlTestDetail((int64_t)handle, c_url, (int)timeoutMs);
    free(c_url);
    return to_jbyte_array_free(env, res);
}

SB_JNI(jbyteArray, nativeSpeedTestCreate)(
    JNIEnv* env, jclass cls,
    jbyteArray profileKey, jbyteArray config, jbyteArray mode, jint timeoutMs,
    jbyteArray serverList, jbyteArray fallbackList, jbyteArray downloadUrl) {
    (void)cls;
    char* c_pk = copy_jbyte_array(env, profileKey);
    char* c_cfg = copy_jbyte_array(env, config);
    char* c_mode = copy_jbyte_array(env, mode);
    char* c_sl = copy_jbyte_array(env, serverList);
    char* c_fl = copy_jbyte_array(env, fallbackList);
    char* c_du = copy_jbyte_array(env, downloadUrl);
    char* res = SBSpeedTestCreate(c_pk, c_cfg, c_mode, (int)timeoutMs, c_sl, c_fl, c_du);
    free(c_pk); free(c_cfg); free(c_mode); free(c_sl); free(c_fl); free(c_du);
    return to_jbyte_array_free(env, res);
}

SB_JNI(jbyteArray, nativeSpeedTestStart)(JNIEnv* env, jclass cls, jlong handle) {
    (void)cls;
    return to_jbyte_array_free(env, SBSpeedTestStart((int64_t)handle));
}

SB_JNI(jbyteArray, nativeSpeedTestResult)(JNIEnv* env, jclass cls, jlong handle) {
    (void)cls;
    return to_jbyte_array_free(env, SBSpeedTestResult((int64_t)handle));
}

SB_JNI(void, nativeSpeedTestCancel)(JNIEnv* env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    SBSpeedTestCancel((int64_t)handle);
}

SB_JNI(void, nativeSpeedTestClose)(JNIEnv* env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    SBSpeedTestClose((int64_t)handle);
}

SB_JNI(jbyteArray, nativeStunTest)(JNIEnv* env, jclass cls, jbyteArray server) {
    (void)cls;
    char* c_srv = copy_jbyte_array(env, server);
    char* res = SBStunTest(c_srv);
    free(c_srv);
    return to_jbyte_array_free(env, res);
}

SB_JNI(jbyteArray, nativeHttpGetViaBox)(JNIEnv* env, jclass cls, jbyteArray url, jint timeoutMs) {
    (void)cls;
    char* c_url = copy_jbyte_array(env, url);
    char* res = SBHttpGetViaBox(c_url, (int)timeoutMs);
    free(c_url);
    return to_jbyte_array_free(env, res);
}

SB_JNI(jlong, nativeSubDnsCreate)(JNIEnv* env, jclass cls, jbyteArray protectPath) {
    (void)cls;
    capture_vm(env);
    char* c_path = copy_jbyte_array(env, protectPath);
    int64_t h = SBSubDnsCreate(c_path);
    free(c_path);
    return (jlong)h;
}

SB_JNI(jbyteArray, nativeSubDnsLookup)(JNIEnv* env, jclass cls, jlong handle, jbyteArray serverJson, jbyteArray domain, jbyteArray strategy) {
    (void)cls;
    char* c_srv = copy_jbyte_array(env, serverJson);
    char* c_dom = copy_jbyte_array(env, domain);
    char* c_str = copy_jbyte_array(env, strategy);
    char* res = SBSubDnsLookup((int64_t)handle, c_srv, c_dom, c_str);
    free(c_srv); free(c_dom); free(c_str);
    return to_jbyte_array_free(env, res);
}

SB_JNI(void, nativeSubDnsCancel)(JNIEnv* env, jclass cls, jlong handle) {
    (void)env; (void)cls;
    SBSubDnsCancel((int64_t)handle);
}
