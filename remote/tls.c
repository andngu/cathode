#define _POSIX_C_SOURCE 200809L

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <pthread.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#include <openssl/bio.h>
#include <openssl/bn.h>
#include <openssl/core_names.h>
#include <openssl/crypto.h>
#include <openssl/err.h>
#include <openssl/evp.h>
#include <openssl/pem.h>
#include <openssl/rand.h>
#include <openssl/rsa.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>

#define ATV_MAX_CONNS        64U
#define ATV_PIN_LEN          32U
#define ATV_MAX_PEM_BYTES    (1024U * 1024U)
#define ATV_MAX_TIMEOUT_MS   300000ULL
#define ATV_CERT_FILENAME    "client.crt"
#define ATV_KEY_FILENAME     "client.key"
#define ATV_PIN_FILENAME     "peer.sha256"
#define ATV_CLIENT_CN        "Cathode"
#define ATV_CERT_VALID_SECS  (10L * 365L * 86400L)

#ifndef PATH_MAX
#define PATH_MAX 4096
#endif

typedef struct {
    pthread_mutex_t io_lock;
    uint64_t gen;
    SSL_CTX *ctx;
    SSL *ssl;
    int fd;
    bool active;
    bool closing;
    uint32_t in_use;
} atv_conn_slot;

static pthread_mutex_t g_table_lock = PTHREAD_MUTEX_INITIALIZER;
static atv_conn_slot g_slots[ATV_MAX_CONNS];
static uint64_t g_next_gen = 1;
static bool g_slots_init = false;

static CRYPTO_ONCE g_bio_once = CRYPTO_ONCE_STATIC_INIT;
static BIO_METHOD *g_sock_bio_meth = NULL;

/* ---------- Time & Poll Helpers ---------- */

static uint64_t atv_now_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0;
    }
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000L);
}

static uint64_t atv_clamp_timeout(uint64_t timeout_ms) {
    return (timeout_ms > ATV_MAX_TIMEOUT_MS) ? ATV_MAX_TIMEOUT_MS : timeout_ms;
}

/* Returns 1 if ready, 0 on timeout, -1 on poll error. */
static int atv_wait_fd(int fd, short events, uint64_t deadline_ms) {
    for (;;) {
        uint64_t now = atv_now_ms();
        if (now >= deadline_ms) {
            return 0;
        }
        uint64_t rem = deadline_ms - now;
        int wait_ms = (rem > (uint64_t)INT_MAX) ? INT_MAX : (int)rem;
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = events;
        pfd.revents = 0;
        int rc = poll(&pfd, 1, wait_ms);
        if (rc > 0) {
            if (pfd.revents & POLLNVAL) {
                return -1;
            }
            return 1;
        }
        if (rc == 0) {
            return 0;
        }
        if (errno == EINTR) {
            continue;
        }
        return -1;
    }
}

/* ---------- SIGPIPE-free Socket BIO ---------- */

static int atv_bio_read(BIO *b, char *buf, int len) {
    if (!b || !buf || len <= 0) {
        return 0;
    }
    int fd = (int)(intptr_t)BIO_get_data(b);
    if (fd < 0) {
        return -1;
    }
    BIO_clear_retry_flags(b);
    ssize_t n;
    do {
        n = recv(fd, buf, (size_t)len, 0);
    } while (n < 0 && errno == EINTR);
    if (n < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK) {
            BIO_set_retry_read(b);
        }
        return -1;
    }
    return (int)n;
}

static int atv_bio_write(BIO *b, const char *buf, int len) {
    if (!b || !buf || len <= 0) {
        return 0;
    }
    int fd = (int)(intptr_t)BIO_get_data(b);
    if (fd < 0) {
        return -1;
    }
    BIO_clear_retry_flags(b);
    ssize_t n;
    do {
        n = send(fd, buf, (size_t)len, MSG_NOSIGNAL);
    } while (n < 0 && errno == EINTR);
    if (n < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK) {
            BIO_set_retry_write(b);
        }
        return -1;
    }
    return (int)n;
}

static long atv_bio_ctrl(BIO *b, int cmd, long num, void *ptr) {
    int fd = b ? (int)(intptr_t)BIO_get_data(b) : -1;
    switch (cmd) {
    case BIO_CTRL_FLUSH:
        return 1;
    case BIO_CTRL_GET_CLOSE:
        return b ? BIO_get_shutdown(b) : 0;
    case BIO_CTRL_SET_CLOSE:
        if (b) {
            BIO_set_shutdown(b, (int)num);
        }
        return 1;
    case BIO_C_GET_FD:
        if (ptr) {
            *(int *)ptr = fd;
        }
        return (long)fd;
    default:
        return 0;
    }
}

static int atv_bio_create(BIO *b) {
    BIO_set_init(b, 0);
    BIO_set_data(b, (void *)(intptr_t)-1);
    BIO_set_shutdown(b, BIO_NOCLOSE);
    return 1;
}

static void atv_init_bio_meth_impl(void) {
    int idx = BIO_get_new_index();
    if (idx < 0) {
        return;
    }
    BIO_METHOD *m = BIO_meth_new(BIO_TYPE_SOURCE_SINK | idx, "atv_nosigpipe_sock");
    if (!m) {
        return;
    }
    if (!BIO_meth_set_create(m, atv_bio_create) ||
        !BIO_meth_set_read(m, atv_bio_read) ||
        !BIO_meth_set_write(m, atv_bio_write) ||
        !BIO_meth_set_ctrl(m, atv_bio_ctrl)) {
        BIO_meth_free(m);
        return;
    }
    g_sock_bio_meth = m;
}

static BIO *atv_new_sock_bio(int fd) {
    if (!CRYPTO_THREAD_run_once(&g_bio_once, atv_init_bio_meth_impl) || !g_sock_bio_meth) {
        return NULL;
    }
    BIO *b = BIO_new(g_sock_bio_meth);
    if (!b) {
        return NULL;
    }
    BIO_set_data(b, (void *)(intptr_t)fd);
    BIO_set_shutdown(b, BIO_NOCLOSE);
    BIO_set_init(b, 1);
    return b;
}

/* ---------- Handle Table ---------- */

static void atv_ensure_slots_locked(void) {
    if (g_slots_init) {
        return;
    }
    for (size_t i = 0; i < ATV_MAX_CONNS; i++) {
        pthread_mutex_init(&g_slots[i].io_lock, NULL);
        g_slots[i].fd = -1;
    }
    g_slots_init = true;
}

static void atv_destroy_conn(SSL *ssl, SSL_CTX *ctx, int fd) {
    if (ssl) {
        if (SSL_is_init_finished(ssl)) {
            ERR_clear_error();
            (void)SSL_shutdown(ssl);
        }
        SSL_free(ssl);
    }
    if (ctx) {
        SSL_CTX_free(ctx);
    }
    if (fd >= 0) {
        close(fd);
    }
}

static uint64_t atv_slot_alloc(SSL_CTX *ctx, SSL *ssl, int fd) {
    pthread_mutex_lock(&g_table_lock);
    atv_ensure_slots_locked();
    for (size_t i = 0; i < ATV_MAX_CONNS; i++) {
        if (!g_slots[i].active && g_slots[i].in_use == 0) {
            uint64_t gen = g_next_gen++;
            if (gen == 0 || (gen >> 48) != 0) {
                g_next_gen = 1;
                gen = g_next_gen++;
            }
            g_slots[i].gen = gen;
            g_slots[i].ctx = ctx;
            g_slots[i].ssl = ssl;
            g_slots[i].fd = fd;
            g_slots[i].active = true;
            g_slots[i].closing = false;
            g_slots[i].in_use = 0;
            pthread_mutex_unlock(&g_table_lock);
            return (gen << 16) | (uint64_t)(i + 1U);
        }
    }
    pthread_mutex_unlock(&g_table_lock);
    return 0;
}

static atv_conn_slot *atv_slot_acquire(uint64_t handle) {
    if (handle == 0) {
        return NULL;
    }
    uint64_t slot_id = handle & 0xFFFFULL;
    uint64_t gen = handle >> 16;
    if (slot_id == 0 || slot_id > ATV_MAX_CONNS || gen == 0) {
        return NULL;
    }
    size_t idx = (size_t)(slot_id - 1U);

    pthread_mutex_lock(&g_table_lock);
    atv_ensure_slots_locked();
    atv_conn_slot *slot = &g_slots[idx];
    if (!slot->active || slot->closing || slot->gen != gen) {
        pthread_mutex_unlock(&g_table_lock);
        return NULL;
    }
    slot->in_use++;
    pthread_mutex_unlock(&g_table_lock);

    pthread_mutex_lock(&slot->io_lock);
    return slot;
}

static void atv_slot_release(atv_conn_slot *slot) {
    if (!slot) {
        return;
    }
    pthread_mutex_unlock(&slot->io_lock);

    SSL *ssl = NULL;
    SSL_CTX *ctx = NULL;
    int fd = -1;

    pthread_mutex_lock(&g_table_lock);
    if (slot->in_use > 0) {
        slot->in_use--;
    }
    if (slot->closing && slot->in_use == 0) {
        ssl = slot->ssl;
        ctx = slot->ctx;
        fd = slot->fd;
        slot->ssl = NULL;
        slot->ctx = NULL;
        slot->fd = -1;
        slot->active = false;
        slot->closing = false;
    }
    pthread_mutex_unlock(&g_table_lock);

    if (ssl || ctx || fd >= 0) {
        atv_destroy_conn(ssl, ctx, fd);
    }
}

/* ---------- Path, Directory & Atomic File Helpers ---------- */

static int atv_copy_dir_path(const uint8_t *dir, size_t dir_len, char out[PATH_MAX]) {
    if (!dir || dir_len == 0 || dir_len >= PATH_MAX - 64) {
        return 0;
    }
    if (memchr(dir, '\0', dir_len) != NULL) {
        return 0;
    }
    while (dir_len > 1 && dir[dir_len - 1] == '/') {
        dir_len--;
    }
    memcpy(out, dir, dir_len);
    out[dir_len] = '\0';
    return 1;
}

/* Open an existing directory without following symlinks and verify owner + 0700 privacy. */
static int atv_open_private_dir(const char *path) {
    int dirfd = open(path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    if (dirfd < 0) {
        return -1;
    }
    struct stat st;
    if (fstat(dirfd, &st) != 0 ||
        !S_ISDIR(st.st_mode) ||
        st.st_uid != geteuid() ||
        (st.st_mode & 0077) != 0) {
        close(dirfd);
        return -1;
    }
    return dirfd;
}

/* Create missing directory components with mode 0700, never chmod existing dirs, verify private leaf. */
static int atv_ensure_private_dir(const char *path) {
    char buf[PATH_MAX];
    size_t len = strlen(path);
    if (len == 0 || len >= sizeof(buf)) {
        return -1;
    }
    memcpy(buf, path, len + 1);

    for (size_t i = (buf[0] == '/') ? 1 : 0; i < len; i++) {
        if (buf[i] == '/') {
            buf[i] = '\0';
            if (mkdir(buf, 0700) != 0 && errno != EEXIST) {
                return -1;
            }
            buf[i] = '/';
        }
    }
    if (mkdir(buf, 0700) != 0 && errno != EEXIST) {
        return -1;
    }
    return atv_open_private_dir(path);
}

static int atv_write_all_fd(int fd, const uint8_t *data, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, data + off, len - off);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            return 0;
        }
        if (n == 0) {
            return 0;
        }
        off += (size_t)n;
    }
    return 1;
}

static int atv_make_tmp_name(const char *prefix, char out[64]) {
    unsigned char rnd[8];
    if (RAND_bytes(rnd, sizeof(rnd)) != 1) {
        return 0;
    }
    int n = snprintf(
        out,
        64,
        ".%s.%02x%02x%02x%02x%02x%02x%02x%02x.tmp",
        prefix,
        rnd[0], rnd[1], rnd[2], rnd[3], rnd[4], rnd[5], rnd[6], rnd[7]);
    return (n > 0 && n < 64) ? 1 : 0;
}

static int atv_write_tmp_private(int dirfd, const char *tmp_name, const uint8_t *data, size_t len) {
    int fd = openat(dirfd, tmp_name, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd < 0) {
        return 0;
    }
    if (fchmod(fd, 0600) != 0 || !atv_write_all_fd(fd, data, len) || fsync(fd) != 0) {
        close(fd);
        (void)unlinkat(dirfd, tmp_name, 0);
        return 0;
    }
    if (close(fd) != 0) {
        (void)unlinkat(dirfd, tmp_name, 0);
        return 0;
    }
    return 1;
}

static uint8_t *atv_read_regular_file(int dirfd, const char *name, bool require_private, size_t *out_len) {
    int fd = openat(dirfd, name, O_RDONLY | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) {
        return NULL;
    }
    struct stat st;
    if (fstat(fd, &st) != 0 ||
        !S_ISREG(st.st_mode) ||
        st.st_uid != geteuid() ||
        st.st_size <= 0 ||
        (uint64_t)st.st_size > ATV_MAX_PEM_BYTES ||
        (require_private && (st.st_mode & 0077) != 0)) {
        close(fd);
        return NULL;
    }
    size_t cap = (size_t)st.st_size;
    uint8_t *buf = (uint8_t *)malloc(cap);
    if (!buf) {
        close(fd);
        return NULL;
    }
    size_t got = 0;
    while (got < cap) {
        ssize_t n = read(fd, buf + got, cap - got);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            OPENSSL_cleanse(buf, cap);
            free(buf);
            close(fd);
            return NULL;
        }
        if (n == 0) {
            break;
        }
        got += (size_t)n;
    }
    /* Reject if the file grew past its stat size while reading. */
    uint8_t extra = 0;
    ssize_t tail;
    do {
        tail = read(fd, &extra, 1);
    } while (tail < 0 && errno == EINTR);
    close(fd);

    if (got == 0 || tail != 0) {
        OPENSSL_cleanse(buf, cap);
        free(buf);
        return NULL;
    }
    *out_len = got;
    return buf;
}

static int atv_no_pass_cb(char *buf, int size, int rwflag, void *u) {
    (void)buf;
    (void)size;
    (void)rwflag;
    (void)u;
    return 0;
}

/* Load client.crt and client.key from dirfd into ctx and verify they form a matching RSA pair. */
static int atv_load_identity_into_ctx(int dirfd, SSL_CTX *ctx) {
    size_t crt_len = 0;
    size_t key_len = 0;
    uint8_t *crt_buf = atv_read_regular_file(dirfd, ATV_CERT_FILENAME, false, &crt_len);
    uint8_t *key_buf = atv_read_regular_file(dirfd, ATV_KEY_FILENAME, true, &key_len);
    BIO *crt_bio = NULL;
    BIO *key_bio = NULL;
    X509 *cert = NULL;
    EVP_PKEY *pkey = NULL;
    int ok = 0;

    if (!crt_buf || !key_buf || crt_len > INT_MAX || key_len > INT_MAX) {
        goto done;
    }
    crt_bio = BIO_new_mem_buf(crt_buf, (int)crt_len);
    key_bio = BIO_new_mem_buf(key_buf, (int)key_len);
    if (!crt_bio || !key_bio) {
        goto done;
    }
    ERR_clear_error();
    cert = PEM_read_bio_X509(crt_bio, NULL, atv_no_pass_cb, NULL);
    pkey = PEM_read_bio_PrivateKey(key_bio, NULL, atv_no_pass_cb, NULL);
    if (!cert || !pkey) {
        goto done;
    }
    if (EVP_PKEY_base_id(pkey) != EVP_PKEY_RSA) {
        goto done;
    }
    if (SSL_CTX_use_certificate(ctx, cert) != 1 ||
        SSL_CTX_use_PrivateKey(ctx, pkey) != 1 ||
        SSL_CTX_check_private_key(ctx) != 1) {
        goto done;
    }
    ok = 1;

done:
    X509_free(cert);
    EVP_PKEY_free(pkey);
    BIO_free(crt_bio);
    BIO_free(key_bio);
    if (key_buf) {
        OPENSSL_cleanse(key_buf, key_len);
        free(key_buf);
    }
    free(crt_buf);
    return ok;
}

static int atv_generate_identity(int dirfd) {
    EVP_PKEY *pkey = NULL;
    X509 *cert = NULL;
    BIGNUM *serial_bn = NULL;
    BIO *crt_bio = NULL;
    BIO *key_bio = NULL;
    char tmp_crt[64];
    char tmp_key[64];
    bool have_tmp_crt = false;
    bool have_tmp_key = false;
    bool linked_key = false;
    int ok = 0;

    ERR_clear_error();
    pkey = EVP_RSA_gen(2048);
    if (!pkey) {
        goto done;
    }
    cert = X509_new();
    if (!cert || X509_set_version(cert, 2) != 1) {
        goto done;
    }

    unsigned char serial_bytes[16];
    if (RAND_bytes(serial_bytes, sizeof(serial_bytes)) != 1) {
        goto done;
    }
    serial_bytes[0] &= 0x7FU;
    serial_bytes[0] |= 0x01U;
    serial_bn = BN_bin2bn(serial_bytes, sizeof(serial_bytes), NULL);
    if (!serial_bn || !BN_to_ASN1_INTEGER(serial_bn, X509_get_serialNumber(cert))) {
        goto done;
    }

    if (!X509_gmtime_adj(X509_getm_notBefore(cert), -86400L) ||
        !X509_gmtime_adj(X509_getm_notAfter(cert), ATV_CERT_VALID_SECS)) {
        goto done;
    }

    X509_NAME *name = X509_get_subject_name(cert);
    if (!name ||
        X509_NAME_add_entry_by_txt(
            name, "CN", MBSTRING_ASC, (const unsigned char *)ATV_CLIENT_CN, -1, -1, 0) != 1 ||
        X509_set_issuer_name(cert, name) != 1 ||
        X509_set_pubkey(cert, pkey) != 1 ||
        X509_sign(cert, pkey, EVP_sha256()) <= 0) {
        goto done;
    }

    crt_bio = BIO_new(BIO_s_mem());
    key_bio = BIO_new(BIO_s_mem());
    if (!crt_bio || !key_bio) {
        goto done;
    }
    if (PEM_write_bio_X509(crt_bio, cert) != 1 ||
        PEM_write_bio_PrivateKey(key_bio, pkey, NULL, NULL, 0, NULL, NULL) != 1) {
        goto done;
    }

    char *crt_ptr = NULL;
    char *key_ptr = NULL;
    long crt_len = BIO_get_mem_data(crt_bio, &crt_ptr);
    long key_len = BIO_get_mem_data(key_bio, &key_ptr);
    if (crt_len <= 0 || key_len <= 0 || !crt_ptr || !key_ptr) {
        goto done;
    }

    if (!atv_make_tmp_name("client.key", tmp_key) || !atv_make_tmp_name("client.crt", tmp_crt)) {
        goto done;
    }
    if (!atv_write_tmp_private(dirfd, tmp_key, (const uint8_t *)key_ptr, (size_t)key_len)) {
        goto done;
    }
    have_tmp_key = true;
    if (!atv_write_tmp_private(dirfd, tmp_crt, (const uint8_t *)crt_ptr, (size_t)crt_len)) {
        goto done;
    }
    have_tmp_crt = true;

    /* Use linkat so existing identity files can never be overwritten, even under races. */
    if (linkat(dirfd, tmp_key, dirfd, ATV_KEY_FILENAME, 0) != 0) {
        goto done;
    }
    linked_key = true;
    if (linkat(dirfd, tmp_crt, dirfd, ATV_CERT_FILENAME, 0) != 0) {
        goto done;
    }
    linked_key = false;

    (void)unlinkat(dirfd, tmp_key, 0);
    (void)unlinkat(dirfd, tmp_crt, 0);
    have_tmp_key = false;
    have_tmp_crt = false;
    (void)fsync(dirfd);
    ok = 1;

done:
    if (linked_key) {
        (void)unlinkat(dirfd, ATV_KEY_FILENAME, 0);
    }
    if (have_tmp_key) {
        (void)unlinkat(dirfd, tmp_key, 0);
    }
    if (have_tmp_crt) {
        (void)unlinkat(dirfd, tmp_crt, 0);
    }
    if (key_bio) {
        char *kp = NULL;
        long kl = BIO_get_mem_data(key_bio, &kp);
        if (kp && kl > 0) {
            OPENSSL_cleanse(kp, (size_t)kl);
        }
        BIO_free(key_bio);
    }
    BIO_free(crt_bio);
    BN_free(serial_bn);
    X509_free(cert);
    EVP_PKEY_free(pkey);
    return ok;
}

/* ---------- Public C ABI (atv_tls_*) ---------- */

int32_t atv_tls_prepare(const uint8_t *dir, size_t dir_len) {
    char dir_path[PATH_MAX];
    if (!atv_copy_dir_path(dir, dir_len, dir_path)) {
        return 0;
    }
    int dirfd = atv_ensure_private_dir(dir_path);
    if (dirfd < 0) {
        return 0;
    }

    struct stat st_crt;
    struct stat st_key;
    int crt_rc = fstatat(dirfd, ATV_CERT_FILENAME, &st_crt, AT_SYMLINK_NOFOLLOW);
    int crt_err = errno;
    int key_rc = fstatat(dirfd, ATV_KEY_FILENAME, &st_key, AT_SYMLINK_NOFOLLOW);
    int key_err = errno;

    int ok = 0;
    if (crt_rc == 0 && key_rc == 0) {
        /* Reuse existing identity without overwriting; verify it loads cleanly. */
        SSL_CTX *ctx = SSL_CTX_new(TLS_client_method());
        if (ctx) {
            ok = atv_load_identity_into_ctx(dirfd, ctx);
            SSL_CTX_free(ctx);
        }
    } else if (crt_rc != 0 && crt_err == ENOENT && key_rc != 0 && key_err == ENOENT) {
        ok = atv_generate_identity(dirfd);
    }
    /* Any orphaned single file or stat error fails without overwriting. */

    close(dirfd);
    return ok ? 1 : 0;
}

/* Serving must never silently create a fresh client identity for a paired TV. */
int32_t atv_tls_load(const uint8_t *dir, size_t dir_len, uint8_t *pin, size_t pin_len) {
    char path[PATH_MAX];
    if (!pin || pin_len != ATV_PIN_LEN || !atv_copy_dir_path(dir, dir_len, path)) {
        return 0;
    }
    int fd = atv_open_private_dir(path);
    if (fd < 0) {
        return 0;
    }
    size_t size = 0;
    uint8_t *digest = atv_read_regular_file(fd, ATV_PIN_FILENAME, true, &size);
    SSL_CTX *ctx = SSL_CTX_new(TLS_client_method());
    int ok = digest && size == ATV_PIN_LEN && ctx && atv_load_identity_into_ctx(fd, ctx);
    if (ok) {
        memcpy(pin, digest, size);
    }
    SSL_CTX_free(ctx);
    free(digest);
    close(fd);
    return ok;
}

uint64_t atv_tls_connect(
    const uint8_t *host,
    size_t host_len,
    uint16_t port,
    const uint8_t *dir,
    size_t dir_len,
    const uint8_t *pin,
    size_t pin_len,
    uint64_t timeout_ms
) {
    if (port == 0 || timeout_ms == 0) {
        return 0;
    }
    if (pin_len != 0 && (pin_len != ATV_PIN_LEN || !pin)) {
        return 0;
    }
    if (!host || host_len == 0 || host_len >= INET_ADDRSTRLEN || memchr(host, '\0', host_len)) {
        return 0;
    }
    char host_buf[INET_ADDRSTRLEN];
    memcpy(host_buf, host, host_len);
    host_buf[host_len] = '\0';

    struct sockaddr_in sa;
    memset(&sa, 0, sizeof(sa));
    sa.sin_family = AF_INET;
    sa.sin_port = htons(port);
    if (inet_pton(AF_INET, host_buf, &sa.sin_addr) != 1) {
        return 0;
    }

    char dir_path[PATH_MAX];
    if (!atv_copy_dir_path(dir, dir_len, dir_path)) {
        return 0;
    }

    uint64_t deadline = atv_now_ms() + atv_clamp_timeout(timeout_ms);

    int dirfd = atv_open_private_dir(dir_path);
    if (dirfd < 0) {
        return 0;
    }

    SSL_CTX *ctx = SSL_CTX_new(TLS_client_method());
    SSL *ssl = NULL;
    BIO *bio = NULL;
    X509 *peer = NULL;
    int fd = -1;

    if (!ctx) {
        close(dirfd);
        return 0;
    }
    if (SSL_CTX_set_min_proto_version(ctx, TLS1_2_VERSION) != 1 ||
        !atv_load_identity_into_ctx(dirfd, ctx)) {
        close(dirfd);
        goto fail;
    }
    close(dirfd);
    dirfd = -1;

    SSL_CTX_set_verify(ctx, SSL_VERIFY_NONE, NULL);
    SSL_CTX_set_options(ctx, SSL_OP_NO_COMPRESSION);
    SSL_CTX_set_mode(ctx, SSL_MODE_ENABLE_PARTIAL_WRITE);

    fd = socket(AF_INET, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        goto fail;
    }
    int one = 1;
    (void)setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));

    int crc = connect(fd, (struct sockaddr *)&sa, sizeof(sa));
    if (crc != 0) {
        if (errno != EINPROGRESS) {
            goto fail;
        }
        if (atv_wait_fd(fd, POLLOUT, deadline) != 1) {
            goto fail;
        }
        int so_err = 0;
        socklen_t so_len = sizeof(so_err);
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &so_err, &so_len) != 0 || so_err != 0) {
            goto fail;
        }
    }

    ssl = SSL_new(ctx);
    bio = atv_new_sock_bio(fd);
    if (!ssl || !bio) {
        BIO_free(bio);
        goto fail;
    }
    SSL_set_bio(ssl, bio, bio);
    bio = NULL; /* owned by ssl */

    for (;;) {
        ERR_clear_error();
        int rc = SSL_connect(ssl);
        if (rc == 1) {
            break;
        }
        int err = SSL_get_error(ssl, rc);
        if (err == SSL_ERROR_WANT_READ) {
            if (atv_wait_fd(fd, POLLIN, deadline) != 1) {
                goto fail;
            }
        } else if (err == SSL_ERROR_WANT_WRITE) {
            if (atv_wait_fd(fd, POLLOUT, deadline) != 1) {
                goto fail;
            }
        } else {
            goto fail;
        }
    }

    peer = SSL_get1_peer_certificate(ssl);
    if (!peer) {
        goto fail;
    }
    if (pin_len == ATV_PIN_LEN) {
        unsigned char md[EVP_MAX_MD_SIZE];
        unsigned int md_len = 0;
        if (X509_digest(peer, EVP_sha256(), md, &md_len) != 1 ||
            md_len != ATV_PIN_LEN ||
            CRYPTO_memcmp(md, pin, ATV_PIN_LEN) != 0) {
            goto fail;
        }
    }
    X509_free(peer);
    peer = NULL;

    uint64_t handle = atv_slot_alloc(ctx, ssl, fd);
    if (handle == 0) {
        goto fail;
    }
    return handle;

fail:
    X509_free(peer);
    atv_destroy_conn(ssl, ctx, fd);
    return 0;
}

int32_t atv_tls_read(uint64_t handle, uint8_t *data, size_t data_len, uint64_t timeout_ms) {
    if (!data || data_len == 0) {
        return -1;
    }
    atv_conn_slot *slot = atv_slot_acquire(handle);
    if (!slot) {
        return -1;
    }

    int chunk = (data_len > (size_t)INT_MAX) ? INT_MAX : (int)data_len;
    uint64_t deadline = atv_now_ms() + atv_clamp_timeout(timeout_ms);
    int32_t ret = -1;

    for (;;) {
        ERR_clear_error();
        int n = SSL_read(slot->ssl, data, chunk);
        if (n > 0) {
            ret = (int32_t)n;
            break;
        }
        int err = SSL_get_error(slot->ssl, n);
        if (err == SSL_ERROR_WANT_READ) {
            int w = atv_wait_fd(slot->fd, POLLIN, deadline);
            if (w == 1) {
                continue;
            }
            ret = (w == 0) ? 0 : -1;
            break;
        }
        if (err == SSL_ERROR_WANT_WRITE) {
            int w = atv_wait_fd(slot->fd, POLLOUT, deadline);
            if (w == 1) {
                continue;
            }
            ret = (w == 0) ? 0 : -1;
            break;
        }
        ret = -1;
        break;
    }

    atv_slot_release(slot);
    return ret;
}

int32_t atv_tls_write(uint64_t handle, const uint8_t *data, size_t data_len, uint64_t timeout_ms) {
    if (data_len > 0 && !data) {
        return 0;
    }
    atv_conn_slot *slot = atv_slot_acquire(handle);
    if (!slot) {
        return 0;
    }
    if (data_len == 0) {
        atv_slot_release(slot);
        return 1;
    }

    uint64_t deadline = atv_now_ms() + atv_clamp_timeout(timeout_ms);
    size_t off = 0;
    int32_t ok = 0;

    while (off < data_len) {
        size_t rem = data_len - off;
        int chunk = (rem > (size_t)INT_MAX) ? INT_MAX : (int)rem;
        ERR_clear_error();
        int n = SSL_write(slot->ssl, data + off, chunk);
        if (n > 0) {
            off += (size_t)n;
            continue;
        }
        int err = SSL_get_error(slot->ssl, n);
        if (err == SSL_ERROR_WANT_WRITE) {
            if (atv_wait_fd(slot->fd, POLLOUT, deadline) != 1) {
                goto done;
            }
            continue;
        }
        if (err == SSL_ERROR_WANT_READ) {
            if (atv_wait_fd(slot->fd, POLLIN, deadline) != 1) {
                goto done;
            }
            continue;
        }
        goto done;
    }
    ok = 1;

done:
    atv_slot_release(slot);
    return ok;
}

void atv_tls_close(uint64_t handle) {
    if (handle == 0) {
        return;
    }
    uint64_t slot_id = handle & 0xFFFFULL;
    uint64_t gen = handle >> 16;
    if (slot_id == 0 || slot_id > ATV_MAX_CONNS || gen == 0) {
        return;
    }
    size_t idx = (size_t)(slot_id - 1U);

    SSL *ssl = NULL;
    SSL_CTX *ctx = NULL;
    int fd = -1;
    int wake_fd = -1;

    pthread_mutex_lock(&g_table_lock);
    atv_ensure_slots_locked();
    atv_conn_slot *slot = &g_slots[idx];
    if (slot->active && !slot->closing && slot->gen == gen) {
        slot->closing = true;
        slot->gen++;
        if (slot->in_use == 0) {
            ssl = slot->ssl;
            ctx = slot->ctx;
            fd = slot->fd;
            slot->ssl = NULL;
            slot->ctx = NULL;
            slot->fd = -1;
            slot->active = false;
            slot->closing = false;
        } else {
            wake_fd = slot->fd;
        }
    }
    pthread_mutex_unlock(&g_table_lock);

    if (wake_fd >= 0) {
        (void)shutdown(wake_fd, SHUT_RDWR);
    }
    if (ssl || ctx || fd >= 0) {
        atv_destroy_conn(ssl, ctx, fd);
    }
}

int32_t atv_tls_peer_der(uint64_t handle, uint8_t *data, size_t data_len) {
    if (!data || data_len == 0) {
        return -1;
    }
    atv_conn_slot *slot = atv_slot_acquire(handle);
    if (!slot) {
        return -1;
    }

    int32_t ret = -1;
    X509 *peer = SSL_get1_peer_certificate(slot->ssl);
    if (peer) {
        int der_len = i2d_X509(peer, NULL);
        if (der_len > 0 && (size_t)der_len <= data_len) {
            unsigned char *p = (unsigned char *)data;
            int written = i2d_X509(peer, &p);
            if (written == der_len) {
                ret = (int32_t)written;
            }
        }
        X509_free(peer);
    }

    atv_slot_release(slot);
    return ret;
}

int32_t atv_tls_pairing_material(uint64_t handle, uint8_t *data, size_t data_len) {
    if (!data || data_len == 0) {
        return -1;
    }
    atv_conn_slot *slot = atv_slot_acquire(handle);
    if (!slot) {
        return -1;
    }

    int32_t ret = -1;
    X509 *client = SSL_get_certificate(slot->ssl);
    X509 *peer = SSL_get1_peer_certificate(slot->ssl);
    BIGNUM *cn = NULL;
    BIGNUM *ce = NULL;
    BIGNUM *pn = NULL;
    BIGNUM *pe = NULL;

    if (!client || !peer) {
        goto done;
    }
    EVP_PKEY *c_pub = X509_get0_pubkey(client);
    EVP_PKEY *p_pub = X509_get0_pubkey(peer);
    if (!c_pub || !p_pub ||
        EVP_PKEY_base_id(c_pub) != EVP_PKEY_RSA ||
        EVP_PKEY_base_id(p_pub) != EVP_PKEY_RSA) {
        goto done;
    }

    if (EVP_PKEY_get_bn_param(c_pub, OSSL_PKEY_PARAM_RSA_N, &cn) != 1 ||
        EVP_PKEY_get_bn_param(c_pub, OSSL_PKEY_PARAM_RSA_E, &ce) != 1 ||
        EVP_PKEY_get_bn_param(p_pub, OSSL_PKEY_PARAM_RSA_N, &pn) != 1 ||
        EVP_PKEY_get_bn_param(p_pub, OSSL_PKEY_PARAM_RSA_E, &pe) != 1) {
        goto done;
    }
    if (!cn || !ce || !pn || !pe ||
        BN_is_zero(cn) || BN_is_negative(cn) ||
        BN_is_zero(ce) || BN_is_negative(ce) ||
        BN_is_zero(pn) || BN_is_negative(pn) ||
        BN_is_zero(pe) || BN_is_negative(pe)) {
        goto done;
    }

    int cn_len = BN_num_bytes(cn);
    int ce_len = BN_num_bytes(ce);
    int pn_len = BN_num_bytes(pn);
    int pe_len = BN_num_bytes(pe);
    if (cn_len <= 0 || ce_len <= 0 || pn_len <= 0 || pe_len <= 0) {
        goto done;
    }

    size_t total = (size_t)cn_len + (size_t)ce_len + (size_t)pn_len + (size_t)pe_len;
    if (total > (size_t)INT32_MAX || total > data_len) {
        goto done;
    }

    uint8_t *out = data;
    if (BN_bn2bin(cn, out) != cn_len) {
        goto done;
    }
    out += cn_len;
    if (BN_bn2bin(ce, out) != ce_len) {
        goto done;
    }
    out += ce_len;
    if (BN_bn2bin(pn, out) != pn_len) {
        goto done;
    }
    out += pn_len;
    if (BN_bn2bin(pe, out) != pe_len) {
        goto done;
    }
    ret = (int32_t)total;

done:
    BN_free(cn);
    BN_free(ce);
    BN_free(pn);
    BN_free(pe);
    X509_free(peer);
    atv_slot_release(slot);
    return ret;
}

int32_t atv_tls_save_pin(const uint8_t *dir, size_t dir_len, const uint8_t *pin, size_t pin_len) {
    if (!pin || pin_len != ATV_PIN_LEN) {
        return 0;
    }
    char dir_path[PATH_MAX];
    if (!atv_copy_dir_path(dir, dir_len, dir_path)) {
        return 0;
    }
    int dirfd = atv_ensure_private_dir(dir_path);
    if (dirfd < 0) {
        return 0;
    }

    /* Refuse to replace a symlink or directory at peer.sha256. */
    struct stat st_pin;
    if (fstatat(dirfd, ATV_PIN_FILENAME, &st_pin, AT_SYMLINK_NOFOLLOW) == 0) {
        if (!S_ISREG(st_pin.st_mode) || st_pin.st_uid != geteuid()) {
            close(dirfd);
            return 0;
        }
    } else if (errno != ENOENT) {
        close(dirfd);
        return 0;
    }

    char tmp_name[64];
    if (!atv_make_tmp_name("peer.sha256", tmp_name)) {
        close(dirfd);
        return 0;
    }
    if (!atv_write_tmp_private(dirfd, tmp_name, pin, ATV_PIN_LEN)) {
        close(dirfd);
        return 0;
    }
    if (renameat(dirfd, tmp_name, dirfd, ATV_PIN_FILENAME) != 0) {
        (void)unlinkat(dirfd, tmp_name, 0);
        close(dirfd);
        return 0;
    }
    (void)fsync(dirfd);
    close(dirfd);
    return 1;
}
