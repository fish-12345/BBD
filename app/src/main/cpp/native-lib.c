#include <string.h>
#include <stdlib.h>
#include <stdio.h>
#include <jni.h>
#include <getopt.h>
#include <pthread.h>

#include "byedpi/log.h"
#include "byedpi/error.h"
#include "byedpi/conn_stats.h"
#include "byedpi/proxy.h"
#include "main.h"

/* 0 — прокси не запущен, 1 — работает, 2 — запрошена остановка.
   Состояние меняется из разных Java-потоков, поэтому под мьютексом. */
enum { PROXY_IDLE = 0, PROXY_RUNNING = 1, PROXY_STOPPING = 2 };

static pthread_mutex_t g_state_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_proxy_state = PROXY_IDLE;

static int proxy_state_try_start(void)
{
    int ok = 0;
    pthread_mutex_lock(&g_state_lock);
    if (g_proxy_state == PROXY_IDLE) {
        g_proxy_state = PROXY_RUNNING;
        ok = 1;
    }
    pthread_mutex_unlock(&g_state_lock);
    return ok;
}

static void proxy_state_finish(void)
{
    pthread_mutex_lock(&g_state_lock);
    g_proxy_state = PROXY_IDLE;
    pthread_mutex_unlock(&g_state_lock);
}

static int proxy_state_request_stop(void)
{
    int ok = 0;
    pthread_mutex_lock(&g_state_lock);
    if (g_proxy_state == PROXY_RUNNING) {
        g_proxy_state = PROXY_STOPPING;
        ok = 1;
    }
    pthread_mutex_unlock(&g_state_lock);
    return ok;
}

JNIEXPORT jint JNICALL
Java_io_github_romanvht_byedpi_core_ByeDpiProxy_jniStartProxy(
        JNIEnv *env, __attribute__((unused)) jobject thiz, jobjectArray args)
{
    if (!proxy_state_try_start()) {
        LOG(LOG_S, "proxy already running");
        return -1;
    }

    int argc = (*env)->GetArrayLength(env, args);

    /* +1 слот под NULL-терминатор, который ждут getopt и main */
    char **argv = calloc(argc + 1, sizeof(char *));
    if (!argv) {
        LOG(LOG_S, "failed to allocate memory for argv");
        proxy_state_finish();
        return -1;
    }

    for (int i = 0; i < argc; i++) {
        jstring arg = (jstring) (*env)->GetObjectArrayElement(env, args, i);
        if (!arg) {
            argv[i] = NULL;
            continue;
        }

        const char *arg_str = (*env)->GetStringUTFChars(env, arg, 0);
        argv[i] = arg_str ? strdup(arg_str) : NULL;
        if (arg_str) (*env)->ReleaseStringUTFChars(env, arg, arg_str);

        (*env)->DeleteLocalRef(env, arg);
    }
    argv[argc] = NULL;

    LOG(LOG_S, "starting proxy with %d args", argc);

    /* Настоящий clearParams() из main.c: освобождает состояние
       предыдущего запуска и возвращает params к значениям по умолчанию. */
    clearParams(NULL, NULL);
    reset_server_fd();

    log_init();
    conn_stats_reset();

    /* optind = 0 (а не 1) полностью сбрасывает состояние getopt. */
    optind = 0;

    int result = main(argc, argv);

    LOG(LOG_S, "proxy return code %d", result);
    proxy_state_finish();

    for (int i = 0; i < argc; i++) free(argv[i]);
    free(argv);

    return result;
}

JNIEXPORT jint JNICALL
Java_io_github_romanvht_byedpi_core_ByeDpiProxy_jniStopProxy(__attribute__((unused)) JNIEnv *env, __attribute__((unused)) jobject thiz)
{
    LOG(LOG_S, "send shutdown to proxy");

    if (!proxy_state_request_stop()) {
        LOG(LOG_S, "proxy is not running");
        return -1;
    }

    /* Если listen-сокет ещё не создан, флаг сохранится и set_server_fd()
       вызовет shutdown() сразу после bind/listen. */
    request_server_stop();

    return 0;
}


JNIEXPORT jstring JNICALL
Java_io_github_romanvht_byedpi_core_ByeDpiProxy_jniReadLogs(
        JNIEnv *env, __attribute__((unused)) jclass clazz)
{
    char *s = log_take_str();
    if (!s) {
        return NULL;
    }
    jstring out = (*env)->NewStringUTF(env, s);
    free(s);
    return out;
}

/* Неразрушающее чтение лога: первая строка результата — общее число
   записанных в буфер байт, дальше идёт хвост лога (до 128 КиБ).
   Буфер при этом не очищается, поэтому "Сохранить логи" продолжает работать. */
JNIEXPORT jstring JNICALL
Java_io_github_romanvht_byedpi_core_ByeDpiProxy_jniPeekLogs(
        JNIEnv *env, __attribute__((unused)) jclass clazz)
{
    size_t total = 0;
    char *snap = log_peek_str(128 * 1024, &total);
    size_t snap_len = snap ? strlen(snap) : 0;

    char head[32];
    int head_len = snprintf(head, sizeof(head), "%zu\n", total);
    if (head_len < 0) {
        head_len = 0;
    }

    char *out = malloc((size_t)head_len + snap_len + 1);
    if (!out) {
        free(snap);
        return NULL;
    }
    if (head_len) {
        memcpy(out, head, (size_t)head_len);
    }
    if (snap_len) {
        memcpy(out + head_len, snap, snap_len);
    }
    out[head_len + snap_len] = 0;

    jstring res = (*env)->NewStringUTF(env, out);
    free(out);
    free(snap);
    return res;
}

JNIEXPORT jstring JNICALL
Java_io_github_romanvht_byedpi_core_ByeDpiProxy_jniConnStats(
        JNIEnv *env, __attribute__((unused)) jclass clazz)
{
    char *snap = conn_stats_snapshot(NULL);
    if (!snap) {
        return NULL;
    }
    jstring out = (*env)->NewStringUTF(env, snap);
    free(snap);
    return out;
}

JNIEXPORT jint JNICALL
Java_io_github_romanvht_byedpi_core_ByeDpiProxy_jniForceClose(
        __attribute__((unused)) JNIEnv *env,
        __attribute__((unused)) jclass clazz)
{
    LOG(LOG_S, "force closing proxy");

    proxy_state_request_stop();

    /* В single-worker это shutdown(listen), в multi-worker — wake
       каждого воркера через eventfd. Дескриптор закрывает сам воркер
       в destroy_pool(); здесь его не трогаем, иначе возможен двойной
       close() и закрытие уже переиспользованного fd. */
    request_server_stop();
    return 0;
}