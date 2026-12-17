#include <jni.h>
#include <sqlite3.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define JNI_METHOD(name) Java_dev_flutterlauncher_home_ScopedSql_##name
#define DB(value) ((Connection *)(intptr_t)(value))
#define STMT(value) ((sqlite3_stmt *)(intptr_t)(value))
typedef struct { sqlite3 *db; int64_t deadline; int altering_main; } Connection;

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * (int64_t)1000 + ts.tv_nsec / 1000000;
}
static int expired(void *context) { return now_ms() > ((Connection *)context)->deadline; }

static void failure(JNIEnv *env, int rc) {
    const char *code;
    switch (rc & 255) {
        case SQLITE_BUSY: case SQLITE_LOCKED: code = "busy"; break;
        case SQLITE_FULL: code = "storage_full"; break;
        case SQLITE_AUTH: case SQLITE_PERM: code = "sql_denied"; break;
        case SQLITE_INTERRUPT: code = "query_timeout"; break;
        case SQLITE_CONSTRAINT: code = "constraint_failed"; break;
        case SQLITE_TOOBIG: code = "too_large"; break;
        case SQLITE_CORRUPT: case SQLITE_NOTADB: code = "database_corrupt"; break;
        case SQLITE_IOERR: case SQLITE_CANTOPEN: code = "storage_unavailable"; break;
        default: code = "invalid_sql"; break;
    }
    jclass type = (*env)->FindClass(env, "dev/flutterlauncher/home/HostError");
    if (!type) return;
    jmethodID ctor = (*env)->GetMethodID(env, type, "<init>", "(Ljava/lang/String;Ljava/lang/String;)V");
    if (!ctor) return;
    jstring id = (*env)->NewStringUTF(env, code);
    jstring message = (*env)->NewStringUTF(env, sqlite3_errstr(rc));
    if (!id || !message) return;
    jthrowable error = (*env)->NewObject(env, type, ctor, id, message);
    if (error) (*env)->Throw(env, error);
}

static int authorize(void *context, int op, const char *one, const char *two,
                     const char *schema, const char *origin) {
    (void)two;
    Connection *conn = context;
    // SQLite rewrites references in the temp schema while renaming a main table or column.
    if (conn->altering_main && !origin && schema && strcmp(schema, "temp") == 0 && one &&
        strcmp(one, "sqlite_temp_master") == 0 && (op == SQLITE_READ || op == SQLITE_UPDATE))
        return SQLITE_OK;
    if (schema && strcmp(schema, "main") != 0) return SQLITE_DENY;
    switch (op) {
        case SQLITE_SELECT: case SQLITE_READ: case SQLITE_RECURSIVE: case SQLITE_FUNCTION:
        case SQLITE_INSERT: case SQLITE_UPDATE: case SQLITE_DELETE:
        case SQLITE_CREATE_TABLE: case SQLITE_DROP_TABLE: case SQLITE_CREATE_INDEX: case SQLITE_DROP_INDEX:
        case SQLITE_CREATE_TRIGGER: case SQLITE_DROP_TRIGGER: case SQLITE_CREATE_VIEW: case SQLITE_DROP_VIEW:
            return SQLITE_OK;
        case SQLITE_ALTER_TABLE:
            conn->altering_main = one && strcmp(one, "main") == 0;
            return conn->altering_main ? SQLITE_OK : SQLITE_DENY;
        default: return SQLITE_DENY;
    }
}

JNIEXPORT jlong JNICALL JNI_METHOD(open)(JNIEnv *env, jclass cls, jstring file) {
    (void)cls;
    const char *path = (*env)->GetStringUTFChars(env, file, NULL);
    if (!path) return 0;
    int sample = strcmp(path, ":memory:") == 0;
    Connection *conn = calloc(1, sizeof(*conn));
    int rc = conn ? sqlite3_open_v2(path, &conn->db, SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE |
            SQLITE_OPEN_NOFOLLOW | SQLITE_OPEN_PRIVATECACHE, NULL) : SQLITE_NOMEM;
    (*env)->ReleaseStringUTFChars(env, file, path);
    if (rc == SQLITE_OK) {
        sqlite3_db_config(conn->db, SQLITE_DBCONFIG_DEFENSIVE, 1, NULL);
        sqlite3_db_config(conn->db, SQLITE_DBCONFIG_TRUSTED_SCHEMA, 0, NULL);
        sqlite3_limit(conn->db, SQLITE_LIMIT_ATTACHED, 0);
        sqlite3_limit(conn->db, SQLITE_LIMIT_LENGTH, 2 * 1024 * 1024);
        sqlite3_limit(conn->db, SQLITE_LIMIT_SQL_LENGTH, 128 * 1024);
        sqlite3_limit(conn->db, SQLITE_LIMIT_COLUMN, 256);
        sqlite3_limit(conn->db, SQLITE_LIMIT_VARIABLE_NUMBER, 512);
        sqlite3_busy_timeout(conn->db, 300);
        rc = sqlite3_exec(conn->db, sample ? "PRAGMA page_size=4096; PRAGMA max_page_count=1024; PRAGMA foreign_keys=ON"
                                         : "PRAGMA foreign_keys=ON", NULL, NULL, NULL);
    }
    if (rc != SQLITE_OK) {
        if (conn) { sqlite3_close(conn->db); free(conn); }
        failure(env, rc);
        return 0;
    }
    sqlite3_set_authorizer(conn->db, authorize, conn);
    sqlite3_progress_handler(conn->db, 1000, expired, conn);
    return (jlong)(intptr_t)conn;
}

JNIEXPORT void JNICALL JNI_METHOD(close)(JNIEnv *env, jclass cls, jlong db) {
    (void)env; (void)cls;
    sqlite3_close_v2(DB(db)->db);
    free(DB(db));
}

// Both connections are host-owned and idle; SQLite copies a consistent image, including user_version.
JNIEXPORT void JNICALL JNI_METHOD(snapshot)(JNIEnv *env, jclass cls, jlong source, jlong target) {
    (void)cls;
    Connection *dest = DB(target);
    sqlite3_backup *copy = sqlite3_backup_init(dest->db,"main",DB(source)->db,"main");
    if (!copy) { failure(env,sqlite3_errcode(dest->db)); return; }
    int step;
    do { step = sqlite3_backup_step(copy,256); } while (step == SQLITE_OK);
    int rc = sqlite3_backup_finish(copy);
    if (step != SQLITE_DONE) failure(env,step);
    else if (rc != SQLITE_OK) failure(env,rc);
}

// Only fixed host commands can bypass the SQL authorizer. Migration version is a bounded integer.
JNIEXPORT jint JNICALL JNI_METHOD(control)(JNIEnv *env, jclass cls, jlong handle, jint operation, jint version) {
    (void)cls;
    Connection *conn = DB(handle);
    char sql[64];
    const char *command;
    switch (operation) {
        case 0: command = "BEGIN IMMEDIATE"; break;
        case 1: command = "COMMIT"; break;
        case 2: if (sqlite3_get_autocommit(conn->db)) return 0; command = "ROLLBACK"; break;
        case 3: command = "PRAGMA user_version"; break;
        case 4: sqlite3_snprintf(sizeof(sql), sql, "PRAGMA user_version=%d", version); command = sql; break;
        case 5: command = "PRAGMA quick_check(1)"; break;
        default: failure(env, SQLITE_MISUSE); return 0;
    }
    conn->deadline = now_ms() + (operation == 5 ? 120000 : 3000);
    sqlite3_set_authorizer(conn->db, NULL, NULL);
    sqlite3_stmt *stmt = NULL;
    int rc = sqlite3_prepare_v2(conn->db, command, -1, &stmt, NULL);
    int result = 0;
    if (rc == SQLITE_OK) {
        rc = sqlite3_step(stmt);
        if (operation == 5) {
            const unsigned char *message = rc == SQLITE_ROW ? sqlite3_column_text(stmt, 0) : NULL;
            if (rc == SQLITE_DONE || (rc == SQLITE_ROW && (!message || strcmp((const char *)message, "ok") != 0)))
                rc = SQLITE_CORRUPT;
        }
        if (rc == SQLITE_ROW) result = sqlite3_column_int(stmt, 0);
        if (rc == SQLITE_DONE || rc == SQLITE_ROW) rc = SQLITE_OK;
    }
    sqlite3_finalize(stmt);
    sqlite3_set_authorizer(conn->db, authorize, conn);
    if (rc != SQLITE_OK) failure(env, rc);
    return result;
}

JNIEXPORT jlong JNICALL JNI_METHOD(prepare)(JNIEnv *env, jclass cls, jlong handle, jbyteArray sql, jint count, jboolean query) {
    (void)cls;
    Connection *conn = DB(handle);
    conn->altering_main = 0;
    conn->deadline = now_ms() + 3000;
    jsize size = (*env)->GetArrayLength(env, sql);
    jbyte *bytes = (*env)->GetByteArrayElements(env, sql, NULL);
    if (!bytes) return 0;
    const char *start = (const char *)bytes, *end = start + size, *tail = NULL;
    sqlite3_stmt *stmt = NULL;
    int rc = memchr(start, 0, size) ? SQLITE_ERROR :
            sqlite3_prepare_v3(conn->db, start, size, SQLITE_PREPARE_NO_VTAB, &stmt, &tail);
    if (rc == SQLITE_OK && stmt) {
        while (tail < end && (*tail == ' ' || *tail == '\n' || *tail == '\r' || *tail == '\t')) ++tail;
        if (tail != end || sqlite3_bind_parameter_count(stmt) != count) rc = SQLITE_MISMATCH;
        else if (query ? !sqlite3_stmt_readonly(stmt) || !sqlite3_column_count(stmt) :
                         sqlite3_stmt_readonly(stmt) || sqlite3_column_count(stmt)) rc = SQLITE_AUTH;
    } else if (rc == SQLITE_OK) rc = SQLITE_ERROR;
    (*env)->ReleaseByteArrayElements(env, sql, bytes, JNI_ABORT);
    if (rc != SQLITE_OK) { sqlite3_finalize(stmt); failure(env, rc); return 0; }
    return (jlong)(intptr_t)stmt;
}

JNIEXPORT void JNICALL JNI_METHOD(finish)(JNIEnv *env, jclass cls, jlong stmt) {
    (void)env; (void)cls; sqlite3_finalize(STMT(stmt));
}
JNIEXPORT void JNICALL JNI_METHOD(bind)(JNIEnv *env, jclass cls, jlong stmt, jint index, jint type,
                                        jlong integer, jdouble real, jbyteArray value) {
    (void)cls;
    int rc;
    if (type == SQLITE_NULL) rc = sqlite3_bind_null(STMT(stmt), index);
    else if (type == SQLITE_INTEGER) rc = sqlite3_bind_int64(STMT(stmt), index, integer);
    else if (type == SQLITE_FLOAT) rc = sqlite3_bind_double(STMT(stmt), index, real);
    else {
        jsize n = (*env)->GetArrayLength(env, value);
        jbyte *p = (*env)->GetByteArrayElements(env, value, NULL);
        if (!p) return;
        rc = type == SQLITE_TEXT ? sqlite3_bind_text(STMT(stmt), index, (char *)p, n, SQLITE_TRANSIENT) :
                                   sqlite3_bind_blob(STMT(stmt), index, p, n, SQLITE_TRANSIENT);
        (*env)->ReleaseByteArrayElements(env, value, p, JNI_ABORT);
    }
    if (rc != SQLITE_OK) failure(env, rc);
}
JNIEXPORT jboolean JNICALL JNI_METHOD(next)(JNIEnv *env, jclass cls, jlong stmt) {
    (void)cls;
    int rc = sqlite3_step(STMT(stmt));
    if (rc != SQLITE_ROW && rc != SQLITE_DONE) failure(env, rc);
    return rc == SQLITE_ROW;
}
JNIEXPORT jint JNICALL JNI_METHOD(columns)(JNIEnv *env, jclass cls, jlong stmt) {
    (void)env; (void)cls; return sqlite3_column_count(STMT(stmt));
}
JNIEXPORT jint JNICALL JNI_METHOD(type)(JNIEnv *env, jclass cls, jlong stmt, jint i) {
    (void)env; (void)cls; return sqlite3_column_type(STMT(stmt), i);
}
JNIEXPORT jlong JNICALL JNI_METHOD(integer)(JNIEnv *env, jclass cls, jlong stmt, jint i) {
    (void)env; (void)cls; return sqlite3_column_int64(STMT(stmt), i);
}
JNIEXPORT jdouble JNICALL JNI_METHOD(real)(JNIEnv *env, jclass cls, jlong stmt, jint i) {
    (void)env; (void)cls; return sqlite3_column_double(STMT(stmt), i);
}
JNIEXPORT jbyteArray JNICALL JNI_METHOD(bytes)(JNIEnv *env, jclass cls, jlong stmt, jint i, jboolean name) {
    (void)cls;
    const void *data;
    int n;
    if (name) {
        data = sqlite3_column_name(STMT(stmt), i);
        if (!data) { failure(env, SQLITE_NOMEM); return NULL; }
        n = (int)strlen(data);
    } else {
        data = sqlite3_column_blob(STMT(stmt), i);
        n = sqlite3_column_bytes(STMT(stmt), i);
    }
    jbyteArray value = (*env)->NewByteArray(env, n);
    if (value && n) (*env)->SetByteArrayRegion(env, value, 0, n, data);
    return value;
}
