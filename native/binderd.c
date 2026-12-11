// SPDX-License-Identifier: GPL-3.0-or-later
//
// binderd.c — PaxDroid 原生 binder daemon（自寫，單檔 C99/POSIX）。
//
// 線協定出處：qemu/src/binder_proto.h（SENSES，GPL-2.0-or-later）與
// qemu/src/guest_binder.c 的 shim 行為。本檔不含上游 daemon 代碼（其本體
// 閉源），只依協定定義與 shim 的收發順序重新實作：
//   - 每客體執行緒一條 Unix stream 連線，pump 連線 HELLO first=2；
//   - daemon->shim 每連線序號連續（HELLO 的 SB_R_OK 給起點）；
//   - SB_WAIT 一次領一則，SB_F_MORE 表示佇列還有工作；
//   - TRANSACT/REPLY 後依序 SB_R_REF*、SB_R_ACK，失敗只給
//     SB_R_FAILED_REPLY / SB_R_DEAD_REPLY（不給 ACK）；
//   - flat_binder_object 16B（32 位元客體，binder protocol v7），
//     offsets 為 uint64 陣列，FD 經 SCM_RIGHTS 隨訊息頭傳。
//
// 架構：單執行緒 poll 事件迴圈，無鎖。訊息分兩種佇列：
//   directed（每連線）：ACK/REF(送出者)/REPLY/FAILED/CLEAR_DEATH_DONE，
//     只能由該連線的 SB_WAIT 領走，避免被同 process 其他執行緒偷走；
//   generic（每 process）：TRANSACTION/REF(給 owner)，任一 waiting
//     執行緒可領，無 waiting 時排隊並通知 pump。
// HELLO / SET_CTX_MGR 的回覆 shim 直接讀（不經 SB_WAIT），故直送。
//
// 模型（0.6.0 重構，照 AEmulator binderd 的驅動模型，GPL-3.0）：
// sb_ 協定本來就是每客體執行緒一條連線，缺的是 daemon 內的
// per-thread transaction stack。同步交易同時掛在送出連線 stack
// （from_parent）與服務連線 stack（to_parent）；BC_REPLY 只能回
// 自己 stack 頂那筆，reply 天生知道回給誰，不再靠 ID/啟發式猜。
// generic 工作只給 stack 空的 waiting 執行緒（ready thread）；
// 巢狀呼叫（服務中反呼原 process）直接投給原呼叫執行緒。
// one-way 逐 node has_async 序列化；SPAWN looper 記賬
// requested/started（REGISTER_LOOPER 才扣賬）。
// 已知簡化（見檔尾註）：無 refcount 計帳、handle 不回收。

#define _POSIX_C_SOURCE 200809L
#define _GNU_SOURCE 1

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

// ------------------------------------------------------------ 協定常數
// 數值照 binder_proto.h 的 enum sb_type / sb_ref 與 flat object 型別。

enum {
    SB_HELLO = 1, SB_SET_CTX_MGR, SB_SET_MAX_THREADS, SB_TRANSACT,
    SB_REPLY, SB_REF, SB_REF_DONE, SB_LOOPER, SB_DEATH, SB_DEAD_DONE,
    SB_WAIT, SB_UNWAIT, SB_BYE, SB_ASYNC_DONE, SB_NODE_FREE
};
enum {
    SB_R_OK = 64, SB_R_ERROR, SB_R_TRANSACTION, SB_R_REPLY, SB_R_COMPLETE,
    SB_R_DEAD_REPLY, SB_R_FAILED_REPLY, SB_R_REF, SB_R_SPAWN,
    SB_R_DEAD_BINDER, SB_R_CLEAR_DEATH_DONE, SB_R_ACK
};
enum { SB_REF_INCREFS = 0, SB_REF_ACQUIRE, SB_REF_RELEASE, SB_REF_DECREFS,
       SB_REF_RELEASE_BUF, SB_REF_DECREFS_BUF };

#define SB_F_MORE       1u
#define SB_F_MAGIC      0x53420000u
#define SB_F_MAGIC_MASK 0xffff0000u
#define SB_MAXFDS       253
#define SB_MAXMSG       (4u * 1024u * 1024u)
#define TF_ONE_WAY      0x01u

#define BINDER_TYPE_BINDER      0x73622a85u   // 'sb*\x85'
#define BINDER_TYPE_WEAK_BINDER 0x77622a85u   // 'wb*\x85'
#define BINDER_TYPE_HANDLE      0x73682a85u   // 'sh*\x85'
#define BINDER_TYPE_WEAK_HANDLE 0x77682a85u   // 'wh*\x85'
#define BINDER_TYPE_FD          0x66642a85u   // 'fd*\x85'

struct sb_hdr {
    uint32_t len;
    uint16_t type;
    uint16_t nfds;
    uint32_t tid;
    uint32_t flags;
};
struct sb_hello { uint32_t pid, uid, gid, first; };
struct sb_txn {
    uint32_t handle, code, flags, sender_pid, sender_euid, pad;
    uint64_t node_ptr, node_cookie, data_size, offsets_size;
};
struct sb_ref { uint32_t op, handle; };
struct sb_ptr_cookie { uint32_t op, pad; uint64_t ptr, cookie; };
struct sb_death { uint32_t op, handle; uint64_t cookie; };

typedef char assert_sb_hdr[sizeof(struct sb_hdr) == 16 ? 1 : -1];
typedef char assert_sb_hello[sizeof(struct sb_hello) == 16 ? 1 : -1];
typedef char assert_sb_txn[sizeof(struct sb_txn) == 56 ? 1 : -1];
typedef char assert_sb_pc[sizeof(struct sb_ptr_cookie) == 24 ? 1 : -1];
typedef char assert_sb_death[sizeof(struct sb_death) == 16 ? 1 : -1];

// ------------------------------------------------------------------ log

static int g_verbose = -1;
static unsigned long long g_txns, g_replies, g_async, g_refs;
static void blog_(uint32_t pid, const char *fmt, ...)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    printf("[%lld.%03ld pid=%u] ", (long long)ts.tv_sec,
           ts.tv_nsec / 1000000L, pid);
    va_list ap;
    va_start(ap, fmt);
    vprintf(fmt, ap);
    va_end(ap);
    putchar('\n');
    fflush(stdout);
}
// Per-transaction lines flooded the host log (17162 of 19609
// lines in the 0.5.6 field log) and froze the shell UI;
// default is quiet with a 10s counter summary, verbose only
// when BINDERD_VERBOSE=1.
static void blog_v(uint32_t pid, const char *fmt, ...)
{
    if (g_verbose < 0) {
        const char *e = getenv("BINDERD_VERBOSE");
        g_verbose = (e && e[0] == '1') ? 1 : 0;
    }
    if (!g_verbose) return;
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    printf("[%lld.%03ld pid=%u] ", (long long)ts.tv_sec,
           ts.tv_nsec / 1000000L, pid);
    va_list ap;
    va_start(ap, fmt);
    vprintf(fmt, ap);
    va_end(ap);
    putchar('\n');
    fflush(stdout);
}

// ------------------------------------------------------------- 資料結構

struct Proc;
struct Conn;
struct Node;
struct Frame;

struct Msg {
    struct Frame *frame;    // 同步交易回指（領走時記 delivered）
    struct Node *async_node; // one-way 目標 node（序列化用，否則 NULL）
    uint32_t async_gen;     // 該 node 第幾筆 one-way（防 stale DONE）
    uint32_t async_code;    // one-way code（log 用）
    struct Msg *next;
    uint16_t type;
    uint8_t *body;
    uint32_t blen;
    int *fds;               // 擁有的 fd，送出或丟棄時關閉
    int nfds;
    size_t sent;            // 已送位元組（hdr+body 連續計）
    int hdr_started;        // hdr 已開始送（序號已定、fd 已交出）
    struct sb_hdr hdr;
};
struct Queue { struct Msg *head, *tail; };

struct Node {
    struct Proc *owner;
    uint64_t ptr, cookie;
    int dead;
    struct Node *next;
    // one-way 序列化（真驅動 node->async_todo）：同一 node 同時只
    // 交付一筆，領走者以 SB_ASYNC_DONE（BC_FREE_BUFFER）放行下一筆。
    // 缺了它，AMS 連發的 scheduleBindApplication 會被
    // scheduleLaunchActivity/CreateService 超車，mInstrumentation
    // 尚 null 就 NPE（0.5.5 場 Launcher/SystemUI 雙死）。
    struct Queue async_q;   // 等放行的 one-way
    int async_busy;         // 已交付一筆、未 DONE
    uint32_t async_gen;     // 已交付筆數（generation）
    long async_since;       // 交付到連線時刻（保險絲，0=未交付）
};

struct Proc {
    uint32_t pid, uid, gid;
    int dead;
    int nconn;
    uint32_t max_threads;
    int started_threads;  // 已 REGISTER_LOOPER 的 looper 數
    int ever_looper;        // 曾 SB_LOOPER（libbinder 程序才 spawn）
    int requested_threads;  // 已要求 spawn、尚未註冊的 looper 數
    struct Queue q;                 // generic 工作
    struct Node **handles;          // index = handle，0 保留給 ctx mgr
    size_t nhandles, caphandles;
    struct Proc *next;
};

struct Conn {
    int fd;
    struct Proc *proc;
    int is_pump;
    int hello_done;
    int waiting;                    // 已送 SB_WAIT 且佇列空
    int closing;                    // 待 sweep 拆除
    uint32_t seq;                   // daemon->shim 序號
    // 入站狀態機：先 hdr（recvmsg 收 fd）再 body
    uint8_t in_hdr[sizeof(struct sb_hdr)];
    size_t in_hdr_got;
    int have_hdr;
    struct sb_hdr cur;
    uint8_t *in_body;
    size_t in_body_got;
    int in_fds[SB_MAXFDS];
    int in_nfds;
    struct Queue dq;                // directed 佇列
    struct Queue out;               // 已交付、待送出
    struct Frame *stack;            // per-thread transaction stack 頂
    int looper;                     // 1=register 2=enter 4=exit
    struct Node *async_node;        // 本連線領走的 one-way node 槽
    uint32_t async_gen;             // 槽內 generation（DONE 對版用）
    struct Conn *next;
};

struct Frame {                      // 同步交易：reply 要回原送出連線
    struct Conn *from;              // 送出連線（斷線後 NULL）
    struct Proc *from_proc;
    struct Proc *to_proc;
    struct Conn *delivered;         // 實際領走的連線（排隊中 NULL）
    struct Msg *msg;                // 排隊中的交易訊息（領走後仍指）
    uint32_t code;
    uint32_t id;                    // 交易 ID（sb_txn.pad 帶，診斷用）
    long since;                     // 建立時刻（monotonic 秒，診斷用）
    struct Frame *from_parent;      // 送出連線 stack 鏈
    struct Frame *to_parent;        // 服務連線 stack 鏈
    struct Frame *next;             // g_frames 全域診斷鏈
};

struct DeathReg {
    struct Node *node;
    struct Proc *proc;              // 登記者
    struct Conn *conn;              // 登記連線（斷線後 NULL）
    uint64_t cookie;
    struct DeathReg *next;
};

static struct Proc *g_procs;
static struct Conn *g_conns;
static struct Node *g_nodes;
static struct Frame *g_frames;      // head = 最新
static uint32_t g_txn_id;           // 同步交易 ID 計數（0=無）
static struct DeathReg *g_deaths;
static struct Node *g_ctx_node;     // handle 0

static void *xmalloc(size_t n)
{
    void *p = malloc(n ? n : 1);
    if (!p) { blog_(0, "OOM %zu", n); exit(1); }
    return p;
}
static void *xcalloc(size_t n, size_t sz)
{
    void *p = calloc(n ? n : 1, sz);
    if (!p) { blog_(0, "OOM"); exit(1); }
    return p;
}

// ------------------------------------------------------------ 訊息佇列

static struct Msg *msg_new(uint16_t type, const void *body, uint32_t blen,
                           int *fds, int nfds)
{
    struct Msg *m = xcalloc(1, sizeof *m);
    m->type = type;
    m->blen = blen;
    if (blen) {
        m->body = xmalloc(blen);
        memcpy(m->body, body, blen);
    }
    if (nfds > 0) {
        m->fds = xmalloc(sizeof(int) * (size_t)nfds);
        memcpy(m->fds, fds, sizeof(int) * (size_t)nfds);
        m->nfds = nfds;
    }
    return m;
}

static void msg_free(struct Msg *m)
{
    if (!m) return;
    if (m->frame) m->frame->msg = NULL;
    for (int i = 0; i < m->nfds; i++)
        if (m->fds[i] >= 0) close(m->fds[i]);
    free(m->fds);
    free(m->body);
    free(m);
}

static void q_push(struct Queue *q, struct Msg *m)
{
    m->next = NULL;
    if (q->tail) q->tail->next = m;
    else q->head = m;
    q->tail = m;
}

static void q_push_head(struct Queue *q, struct Msg *m)
{
    m->next = q->head;
    q->head = m;
    if (!q->tail) q->tail = m;
}

static struct Msg *q_pop(struct Queue *q)
{
    struct Msg *m = q->head;
    if (m) {
        q->head = m->next;
        if (!q->head) q->tail = NULL;
        m->next = NULL;
    }
    return m;
}

static void q_clear(struct Queue *q)
{
    struct Msg *m;
    while ((m = q_pop(q)) != NULL) msg_free(m);
}

// ------------------------------------------------- per-thread stack
// 交易同時掛兩條 stack：送出連線（等回覆）與服務連線（交付後）。
// 任一端先離開都可從 stack 中段摘除（巢狀呼叫時不在頂）。

static struct Frame **stack_link(struct Conn *c, struct Frame *f)
{
    return f->delivered == c ? &f->to_parent : &f->from_parent;
}
static void stack_remove(struct Conn *c, struct Frame *f)
{
    if (!c) return;
    for (struct Frame **pp = &c->stack; *pp; pp = stack_link(c, *pp))
        if (*pp == f) { *pp = *stack_link(c, f); return; }
}
static void frame_unlink(struct Frame *f)
{
    stack_remove(f->from, f);
    stack_remove(f->delivered, f);
    struct Frame **pp = &g_frames;
    while (*pp && *pp != f) pp = &(*pp)->next;
    if (*pp) *pp = f->next;
}

// -------------------------------------------------------------- 送出面

static void conn_flush(struct Conn *c);

// 這則之後是否還有工作（SB_F_MORE）：out 後續、directed、generic 任一。
static int more_after(struct Conn *c, struct Msg *m)
{
    if (m->next || c->dq.head) return 1;
    if (c->proc && c->proc->q.head) return 1;
    return 0;
}

static void conn_flush(struct Conn *c)
{
    while (c->out.head && !c->closing) {
        struct Msg *m = c->out.head;
        if (!m->hdr_started) {
            memset(&m->hdr, 0, sizeof m->hdr);
            m->hdr.len = (uint32_t)(sizeof m->hdr + m->blen);
            m->hdr.type = m->type;
            m->hdr.nfds = (uint16_t)m->nfds;
            m->hdr.tid = ++c->seq;  // 序號在實際送出時定，保證連續
            m->hdr.flags = SB_F_MAGIC |
                           (more_after(c, m) ? SB_F_MORE : 0);
        }
        // hdr 段：帶 fd 時必須 sendmsg（fd 隨首段交出）
        while (m->sent < sizeof m->hdr) {
            ssize_t n;
            const uint8_t *p = (const uint8_t *)&m->hdr + m->sent;
            size_t left = sizeof m->hdr - m->sent;
            if (m->nfds > 0 && !m->hdr_started) {
                char cbuf[CMSG_SPACE(sizeof(int) * SB_MAXFDS)];
                struct iovec iov = { (void *)p, left };
                struct msghdr mh;
                memset(&mh, 0, sizeof mh);
                mh.msg_iov = &iov;
                mh.msg_iovlen = 1;
                mh.msg_control = cbuf;
                mh.msg_controllen =
                    CMSG_SPACE(sizeof(int) * (size_t)m->nfds);
                struct cmsghdr *cm = CMSG_FIRSTHDR(&mh);
                cm->cmsg_level = SOL_SOCKET;
                cm->cmsg_type = SCM_RIGHTS;
                cm->cmsg_len =
                    CMSG_LEN(sizeof(int) * (size_t)m->nfds);
                memcpy(CMSG_DATA(cm), m->fds,
                       sizeof(int) * (size_t)m->nfds);
                n = sendmsg(c->fd, &mh, MSG_NOSIGNAL);
            } else {
                n = send(c->fd, p, left, MSG_NOSIGNAL);
            }
            if (n < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) return;
                c->closing = 1;
                return;
            }
            if (n == 0) { c->closing = 1; return; }
            m->hdr_started = 1;
            m->sent += (size_t)n;
        }
        if (m->nfds > 0) {          // fd 已交給對端，本地關閉
            for (int i = 0; i < m->nfds; i++) close(m->fds[i]);
            free(m->fds);
            m->fds = NULL;
            m->nfds = 0;
        }
        while (m->sent < sizeof m->hdr + m->blen) {
            size_t off = m->sent - sizeof m->hdr;
            ssize_t n = send(c->fd, m->body + off, m->blen - off,
                             MSG_NOSIGNAL);
            if (n < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) return;
                c->closing = 1;
                return;
            }
            if (n == 0) { c->closing = 1; return; }
            m->sent += (size_t)n;
        }
        q_pop(&c->out);
        msg_free(m);
    }
}

// 直送（HELLO / SET_CTX_MGR 回覆、pump 通知）：不經 SB_WAIT。
static void send_direct(struct Conn *c, uint16_t type,
                        const void *body, uint32_t blen)
{
    if (c->closing) return;
    q_push(&c->out, msg_new(type, body, blen, NULL, 0));
    conn_flush(c);
}

// -------------------------------------------------------------- 投遞面

static void maybe_spawn(struct Proc *p);

// SB_WAIT 領一則：directed 優先，其次 generic。領到回 1。
// generic 只給 ready thread（stack 空）：正等回覆或服務中的執行緒
// 只領 directed（自己的 reply / 巢狀來電），不被新工作插隊——
// 真驅動 deliverable 同形。SPAWN 例外：waitForResponse 也認它。
static int conn_deliver_one(struct Conn *c)
{
    struct Msg *m = q_pop(&c->dq);
    if (!m && c->proc && c->proc->q.head &&
        (!c->stack || c->proc->q.head->type == SB_R_SPAWN))
        m = q_pop(&c->proc->q);
    if (!m) return 0;
    if (m->frame) {
        m->frame->delivered = c;
        m->frame->to_parent = c->stack;
        c->stack = m->frame;
    }
    if (m->async_node) {
        c->async_node = m->async_node;
        c->async_gen = m->async_gen;
        m->async_node->async_since = (long)time(NULL);
    }
    uint16_t type = m->type;  // conn_flush 送完即 msg_free，不可事後讀 m
    q_push(&c->out, m);
    conn_flush(c);
    // AE deliver() 形狀：工作交付給 looper 且無 ready thread 時
    // 要求再開一條（requested 未清不重發，started 上限 max）。
    // 0.6.0 場此處事後讀 m->type 是 use-after-free：media 三筆
    // ADD_SERVICE 後 binderd rc=139，sm 隨之退出、services=4。
    if (type == SB_R_TRANSACTION && c->proc) maybe_spawn(c->proc);
    return 1;
}

static void enqueue_directed(struct Conn *c, struct Msg *m)
{
    if (!c || c->closing) { msg_free(m); return; }
    q_push(&c->dq, m);
    if (c->waiting) {
        c->waiting = 0;
        conn_deliver_one(c);
    }
}

static void pump_notify(struct Proc *p)
{
    for (struct Conn *c = g_conns; c; c = c->next) {
        if (c->proc == p && c->is_pump && !c->closing) {
            send_direct(c, SB_R_OK, NULL, 0);
            return;
        }
    }
}

// generic 工作投遞：回實際領走的連線（排隊中回 NULL）。
static struct Conn *enqueue_proc(struct Proc *p, struct Msg *m)
{
    if (!p || p->dead) { msg_free(m); return NULL; }
    for (struct Conn *c = g_conns; c; c = c->next) {
        if (c->proc == p && !c->is_pump && !c->closing &&
            c->waiting && !c->dq.head && !c->stack) {
            c->waiting = 0;
            if (m->frame) {
                m->frame->delivered = c;
                m->frame->to_parent = c->stack;
                c->stack = m->frame;
            }
            if (m->async_node) {
                c->async_node = m->async_node;
                c->async_gen = m->async_gen;
                m->async_node->async_since = (long)time(NULL);
            }
            uint16_t type = m->type;  // flush 後 m 已釋放（同上 UAF）
            q_push(&c->out, m);
            conn_flush(c);
            if (type == SB_R_TRANSACTION) maybe_spawn(p);
            return c;
        }
    }
    int was_empty = p->q.head == NULL;
    q_push(&p->q, m);
    if (was_empty) pump_notify(p);  // 佇列空->有工作才通知，避免灌爆
    return NULL;
}

// BR_SPAWN_LOOPER（真驅動 binder_proc_transaction）：工作排進
// process 佇列且無 waiting 執行緒時，要求客體再開一條 looper
// 執行緒（上限 max_threads，未設以 libbinder 預設 15 計）。
// 缺了它，池內執行緒全被同步呼叫佔滿（巢狀呼叫互相等待）時
// 新工作永遠沒人領：0.5.13 場 services=53 全註冊、狀態列已畫
// 出，txns 卻在 t=35s 後凍結、SCREEN_ON/TIME_TICK broadcast
// 連環 timeout、Watchdog 殺 system_server，CPU 0% 純死鎖；
// 時好時壞看當場巢狀深度有沒有吃滿池子（0.5.7 曾 PASS）。
// 只對曾註冊 looper 的 libbinder 程序發：servicemanager 是
// 自寫小解析器，不認 BR_SPAWN_LOOPER，發給它會害它退出。
// spawn 訊息插佇列頭：任一執行緒下次 SB_WAIT 先領到它、開新
// 執行緒，新執行緒再領真正的工作（waitForResponse 與
// executeCommand 都認 BR_SPAWN_LOOPER）。
static void maybe_spawn(struct Proc *p)
{
    if (!p->ever_looper || p->dead) return;
    if (g_ctx_node && g_ctx_node->owner == p) return;  // ctx mgr 自寫解析器不認 SPAWN（0.5.14 場它也送 SB_LOOPER，ever_looper 擋不住，收到 SPAWN 即退出 rc=0）
    if (p->requested_threads > 0) return;       // 已有未註冊的請求
    for (struct Conn *c = g_conns; c; c = c->next)
        if (c->proc == p && !c->is_pump && !c->closing && c->waiting &&
            !c->dq.head && !c->stack)
            return;                             // 有 ready thread，不必開
    uint32_t max = p->max_threads ? p->max_threads : 15;
    if (p->started_threads >= (int)max) return;
    p->requested_threads++;
    q_push_head(&p->q, msg_new(SB_R_SPAWN, NULL, 0, NULL, 0));
    // sb_ 一次領一則：SPAWN 排在工作前面，領到的執行緒先開新
    // looper 再回來領工作（真驅動同批 BR_SPAWN_LOOPER 在前）。
    blog_(p->pid, "SPAWN_LOOPER requested started=%d requested=%d max=%u",
          p->started_threads, p->requested_threads, max);
    pump_notify(p);
}

// one-way 交付：node 忙或已有排隊者就排隊，否則標忙後投遞。
static void async_submit(struct Node *node, struct Msg *m, uint32_t code)
{
    m->async_node = node;
    m->async_code = code;
    if (node->async_busy || node->async_q.head) {
        q_push(&node->async_q, m);
        blog_v(node->owner->pid, "ASYNC queued code=%u (node busy, one-way serialized)",
              code);
        return;
    }
    node->async_busy = 1;
    m->async_gen = ++node->async_gen;
    node->async_since = 0;
    enqueue_proc(node->owner, m);
}

// 放行 node 的下一筆 one-way（SB_ASYNC_DONE / 保險絲 / 連線拆除）。
static void async_release(struct Node *node, const char *why)
{
    node->async_busy = 0;
    node->async_since = 0;
    struct Msg *m = q_pop(&node->async_q);
    blog_v(node->owner->pid, "ASYNC release (%s) next=%s", why,
          m ? "yes" : "no");
    if (!m) return;
    if (node->owner->dead || node->dead) { msg_free(m); 
        // 後續排隊者一併丟棄
        q_clear(&node->async_q);
        return;
    }
    node->async_busy = 1;
    m->async_gen = ++node->async_gen;
    enqueue_proc(node->owner, m);
}

// -------------------------------------------------------- proc / node

static struct Proc *proc_find(uint32_t pid)
{
    for (struct Proc *p = g_procs; p; p = p->next)
        if (p->pid == pid && !p->dead) return p;
    return NULL;
}

static struct Proc *proc_get(uint32_t pid, uint32_t uid, uint32_t gid)
{
    struct Proc *p = proc_find(pid);
    if (p) return p;
    p = xcalloc(1, sizeof *p);
    p->pid = pid;
    p->uid = uid;
    p->gid = gid;
    p->caphandles = 16;
    p->handles = xcalloc(p->caphandles, sizeof *p->handles);
    p->nhandles = 1;                // handle 0 = context manager
    p->next = g_procs;
    g_procs = p;
    return p;
}

static struct Node *node_get(struct Proc *owner, uint64_t ptr,
                             uint64_t cookie)
{
    for (struct Node *n = g_nodes; n; n = n->next)
        if (n->owner == owner && n->ptr == ptr && n->cookie == cookie)
            return n;
    struct Node *n = xcalloc(1, sizeof *n);
    n->owner = owner;
    n->ptr = ptr;
    n->cookie = cookie;
    n->next = g_nodes;
    g_nodes = n;
    return n;
}

// 給 proc 配 handle 指到 node（已有則複用，handle 不回收）。
static uint32_t handle_alloc(struct Proc *p, struct Node *node)
{
    for (size_t i = 1; i < p->nhandles; i++)
        if (p->handles[i] == node) return (uint32_t)i;
    if (p->nhandles == p->caphandles) {
        p->caphandles *= 2;
        p->handles = realloc(p->handles,
                             p->caphandles * sizeof *p->handles);
        if (!p->handles) { blog_(0, "OOM handles"); exit(1); }
    }
    p->handles[p->nhandles] = node;
    return (uint32_t)p->nhandles++;
}

static struct Node *handle_lookup(struct Proc *p, uint32_t handle)
{
    if (handle == 0) return g_ctx_node;
    if (handle < p->nhandles) return p->handles[handle];
    return NULL;
}

// ------------------------------------------------------- Parcel 解析
// 2.3 Parcel 字串：int32 len（字元數）、UTF-16LE、NUL、補齊 4B。
// 介面 token 前有 int32 strict。解析失敗回 0，不礙事。

static int parcel_str16(const uint8_t *d, uint64_t dsize, uint64_t off,
                        char *out, size_t outn, uint64_t *next)
{
    if (off + 4 > dsize) return 0;
    int32_t len;
    memcpy(&len, d + off, 4);
    if (len < 0 || len > 512) return 0;
    uint64_t bytes = (uint64_t)(len + 1) * 2;
    if (off + 4 + bytes > dsize) return 0;
    size_t k = 0;
    for (int32_t i = 0; i < len && k + 1 < outn; i++) {
        uint16_t ch;
        memcpy(&ch, d + off + 4 + (uint64_t)i * 2, 2);
        out[k++] = (ch >= 0x20 && ch < 0x7f) ? (char)ch : '?';
    }
    out[k] = 0;
    if (next) *next = off + 4 + ((bytes + 3) & ~3ull);
    return 1;
}

// 回 1 並填 iface；name 非 NULL 時再解析緊跟的服務名字串。
static int parcel_iface_name(const uint8_t *d, uint64_t dsize,
                             char *iface, size_t in,
                             char *name, size_t nn)
{
    uint64_t next = 0;
    iface[0] = 0;
    if (name) name[0] = 0;
    if (!parcel_str16(d, dsize, 4, iface, in, &next)) return 0;
    if (name) parcel_str16(d, dsize, next, name, nn, NULL);
    return 1;
}

// ---------------------------------------------------------- 物件翻譯

struct FlatObj { uint32_t type, flags, handle, cookie; };

// 驗證一趟：handle 都存在、FD 物件數與 SCM fd 數相符。
// 回 0 可翻譯，-1 失敗（呼叫端給 FAILED_REPLY）。
static int translate_check(struct Proc *sender, const uint8_t *data,
                           uint64_t dsize, const uint64_t *offs,
                           uint64_t noff, int nfds)
{
    int nfdobj = 0;
    for (uint64_t i = 0; i < noff; i++) {
        if (offs[i] % 4 || offs[i] + 16 > dsize) return -1;
        struct FlatObj o;
        memcpy(&o, data + offs[i], 16);
        switch (o.type) {
        case BINDER_TYPE_BINDER:
        case BINDER_TYPE_WEAK_BINDER:
            break;
        case BINDER_TYPE_HANDLE:
        case BINDER_TYPE_WEAK_HANDLE:
            if (!handle_lookup(sender, o.handle)) return -1;
            break;
        case BINDER_TYPE_FD:
            nfdobj++;
            break;
        default:
            blog_(sender->pid, "TRANSLATE unknown object type=0x%08x "
                  "passed through", o.type);
            break;
        }
    }
    if (nfdobj != nfds) {
        blog_(sender->pid, "TRANSLATE FD objects=%d but SCM fds=%d",
              nfdobj, nfds);
        return -1;
    }
    return 0;
}

// 翻譯 data 內物件（原地改副本）。sender_conn 收 SB_R_REF（BINDER 類）。
// out_fds 收轉發 fd（所有權移交呼叫端），回轉發 fd 數。
// 注意 FD 物件在線上的 handle 是客體原 fd 號（shim 不改寫），
// 對應關係靠 FD 物件出現順序對 SCM_RIGHTS 順序；轉發時改寫為序號。
static int translate(struct Conn *sender_conn, struct Proc *sender,
                     struct Proc *recipient, uint8_t *data,
                     const uint64_t *offs, uint64_t noff,
                     const int *in_fds, int *out_fds)
{
    int nout = 0;
    for (uint64_t i = 0; i < noff; i++) {
        struct FlatObj o;
        memcpy(&o, data + offs[i], 16);
        int weak = (o.type == BINDER_TYPE_WEAK_BINDER ||
                    o.type == BINDER_TYPE_WEAK_HANDLE);
        switch (o.type) {
        case BINDER_TYPE_BINDER:
        case BINDER_TYPE_WEAK_BINDER: {
            struct Node *node = node_get(sender, o.handle, o.cookie);
            struct sb_ptr_cookie pc;
            memset(&pc, 0, sizeof pc);
            pc.op = weak ? SB_REF_INCREFS : SB_REF_ACQUIRE;
            pc.ptr = o.handle;
            pc.cookie = o.cookie;
            enqueue_directed(sender_conn,
                             msg_new(SB_R_REF, &pc, sizeof pc, NULL, 0));
            if (recipient != sender) {
                o.type = weak ? BINDER_TYPE_WEAK_HANDLE
                              : BINDER_TYPE_HANDLE;
                o.handle = handle_alloc(recipient, node);
                o.cookie = 0;
            }
            break;
        }
        case BINDER_TYPE_HANDLE:
        case BINDER_TYPE_WEAK_HANDLE: {
            struct Node *node = handle_lookup(sender, o.handle);
            if (recipient == node->owner) {
                o.type = weak ? BINDER_TYPE_WEAK_BINDER
                              : BINDER_TYPE_BINDER;
                o.handle = (uint32_t)node->ptr;
                o.cookie = (uint32_t)node->cookie;
            } else {
                o.handle = handle_alloc(recipient, node);
                o.cookie = 0;
            }
            break;
        }
        case BINDER_TYPE_FD:
            out_fds[nout] = in_fds[nout];
            o.handle = (uint32_t)nout;
            nout++;
            break;
        default:
            break;
        }
        memcpy(data + offs[i], &o, 16);
    }
    return nout;
}

static void frame_free(struct Frame *f)
{
    frame_unlink(f);
    if (f->msg) f->msg->frame = NULL;
    free(f);
}

// ------------------------------------------------------- 交易處理

static void reply_fail(struct Conn *c, int dead, const char *why)
{
    blog_(c->proc ? c->proc->pid : 0, "FAILED %s -> %s", why,
          dead ? "DEAD_REPLY" : "FAILED_REPLY");
    enqueue_directed(c, msg_new(dead ? SB_R_DEAD_REPLY
                                     : SB_R_FAILED_REPLY,
                                NULL, 0, NULL, 0));
}

static void handle_txn(struct Conn *c, int is_reply,
                       const uint8_t *body, uint32_t blen,
                       int *fds, int nfds)
{
    struct Proc *sender = c->proc;
    if (blen < sizeof(struct sb_txn)) {
        if (is_reply)
            enqueue_directed(c, msg_new(SB_R_ACK, NULL, 0, NULL, 0));
        else
            reply_fail(c, 0, "short txn body");
        return;
    }
    struct sb_txn t;
    memcpy(&t, body, sizeof t);
    if (t.data_size > SB_MAXMSG || t.offsets_size > SB_MAXMSG ||
        sizeof t + t.data_size + t.offsets_size != blen ||
        t.offsets_size % 8) {
        if (is_reply)
            enqueue_directed(c, msg_new(SB_R_ACK, NULL, 0, NULL, 0));
        else
            reply_fail(c, 0, "txn size mismatch");
        return;
    }
    const uint8_t *data = body + sizeof t;
    const uint64_t *offs =
        (const uint64_t *)(data + t.data_size);
    uint64_t noff = t.offsets_size / 8;

    struct Node *target = NULL;
    struct Proc *recipient = NULL;
    struct Frame *frame = NULL;
    if (!is_reply) {
        char iface[128], name[128];
        int has_iface = parcel_iface_name(data, t.data_size,
                                          iface, sizeof iface,
                                          name, sizeof name);
        g_txns++;
        blog_v(sender->pid,
              "TRANSACT handle=%u code=%u flags=0x%x data_size=%llu "
              "objects=%llu iface=%s",
              t.handle, t.code, t.flags,
              (unsigned long long)t.data_size,
              (unsigned long long)noff, has_iface ? iface : "-");
        if (t.handle == 0 && t.code == 3)
            blog_(sender->pid, "ADD_SERVICE name=%s iface=%s",
                  name[0] ? name : "?", iface[0] ? iface : "?");
        else if (t.handle == 0 && (t.code == 1 || t.code == 2))
            blog_v(sender->pid, "%s name=%s iface=%s",
                  t.code == 1 ? "GET_SERVICE" : "CHECK_SERVICE",
                  name[0] ? name : "?", iface[0] ? iface : "?");
        target = handle_lookup(sender, t.handle);
        if (!target) {
            reply_fail(c, 0, t.handle == 0 ? "no context manager"
                                           : "unknown handle");
            return;
        }
        recipient = target->owner;
        if (recipient->dead || target->dead) {
            reply_fail(c, 1, "target dead");
            return;
        }
    } else {
        g_replies++;
        blog_v(sender->pid, "REPLY code=%u flags=0x%x data_size=%llu "
              "objects=%llu", t.code, t.flags,
              (unsigned long long)t.data_size,
              (unsigned long long)noff);
        // reply 只能回自己 stack 頂正在服務的那筆（驅動原形）：
        // 頂不是服務中的交易就拒絕，不碰別人的交易。pad ID 只作
        // 對版診斷，不再參與對回。
        if (!c->stack || c->stack->delivered != c) {
            blog_(sender->pid,
                  "REPLY refused: stack top is not a served call "
                  "(id=%u), dropped", t.pad);
            enqueue_directed(c, msg_new(SB_R_ACK, NULL, 0, NULL, 0));
            return;
        }
        frame = c->stack;
        if (t.pad && t.pad != frame->id)
            blog_(sender->pid, "REPLY id=%u != stack top id=%u",
                  t.pad, frame->id);
        recipient = frame->from_proc;
        if (!frame->from || frame->from->closing ||
            recipient->dead) {
            blog_(sender->pid, "REPLY to dead sender pid=%u, dropped",
                  recipient->pid);
            frame_free(frame);
            enqueue_directed(c, msg_new(SB_R_ACK, NULL, 0, NULL, 0));
            return;
        }
    }

    if (translate_check(sender, data, t.data_size, offs, noff,
                        nfds) < 0) {
        if (is_reply) {
            // 原送出者收 FAILED，回覆者照收 ACK（shim 在等它）。
            if (frame->from && !frame->from->closing)
                reply_fail(frame->from, 0, "reply bad objects");
            frame_free(frame);
            enqueue_directed(c, msg_new(SB_R_ACK, NULL, 0, NULL, 0));
        } else {
            reply_fail(c, 0, "bad objects");
        }
        return;
    }
    // 組出站訊息：sb_txn + 翻譯後 data + offsets
    uint32_t out_blen = (uint32_t)(sizeof t + t.data_size +
                                   t.offsets_size);
    uint8_t *out = xmalloc(out_blen);
    struct sb_txn ot;
    memset(&ot, 0, sizeof ot);
    ot.code = t.code;
    ot.flags = t.flags;
    ot.sender_pid = sender->pid;
    ot.sender_euid = sender->uid;
    if (!is_reply && target) {
        ot.node_ptr = target->ptr;
        ot.node_cookie = target->cookie;
    }
    ot.data_size = t.data_size;
    ot.offsets_size = t.offsets_size;
    uint32_t txn_id = 0;
    if (!is_reply && !(t.flags & TF_ONE_WAY)) {
        txn_id = ++g_txn_id;
        if (!txn_id) txn_id = ++g_txn_id;
        ot.pad = txn_id;
    }
    memcpy(out, &ot, sizeof ot);
    memcpy(out + sizeof ot, data, (size_t)t.data_size);
    memcpy(out + sizeof ot + t.data_size, offs,
           (size_t)t.offsets_size);
    int *out_fds = nfds ? xmalloc(sizeof(int) * (size_t)nfds) : NULL;
    int nout = translate(c, sender, recipient, out + sizeof ot,
                         offs, noff, fds, out_fds);
    // in_fds 所有權已移交 out_fds（同一批 fd），呼叫端勿再關。
    for (int i = 0; i < nfds; i++) fds[i] = -1;

    struct Msg *m = msg_new(is_reply ? SB_R_REPLY : SB_R_TRANSACTION,
                            out, out_blen, out_fds, nout);
    free(out);
    free(out_fds);
    if (is_reply) {
        enqueue_directed(frame->from, m);
        // Host SF gate watches for the first REPLY delivered;
        // logging every reply was half the flood.
        static int reply_logged;
        if (!reply_logged) {
            reply_logged = 1;
            blog_(sender->pid, "REPLY delivered to pid=%u",
                  recipient->pid);
        }
        frame_free(frame);
    } else if (!(t.flags & TF_ONE_WAY)) {
        struct Frame *f = xcalloc(1, sizeof *f);
        f->from = c;
        f->from_proc = sender;
        f->to_proc = recipient;
        f->code = t.code;
        f->id = txn_id;
        {
            struct timespec ts;
            clock_gettime(CLOCK_MONOTONIC, &ts);
            f->since = (long)ts.tv_sec;
        }
        f->msg = m;
        m->frame = f;
        f->next = g_frames;
        g_frames = f;
        f->from_parent = c->stack;
        c->stack = f;
        // 巢狀呼叫：我正服務原 process 的呼叫、現在反呼它——直接
        // 投給原呼叫執行緒（它在等我的 reply，領得到巢狀來電），
        // 不進 generic 佇列跟池子互等（驅動 target_thread 同形）。
        struct Conn *target_conn = NULL;
        for (struct Frame *x = f->from_parent; x;
             x = stack_link(c, x) ? *stack_link(c, x) : NULL)
            if (x->delivered == c && x->from &&
                x->from_proc == recipient && !x->from->closing) {
                target_conn = x->from;
                break;
            }
        if (target_conn)
            enqueue_directed(target_conn, m);
        else
            enqueue_proc(recipient, m);
    } else {
        async_submit(target, m, t.code);
    }
    enqueue_directed(c, msg_new(SB_R_ACK, NULL, 0, NULL, 0));
}

// ------------------------------------------------------------ 死亡面

static void proc_died(struct Proc *p)
{
    if (p->dead) return;
    p->dead = 1;
    blog_(p->pid, "DEATH process died");
    q_clear(&p->q);
    for (struct Node *n = g_nodes; n; n = n->next)
        if (n->owner == p) {
            n->dead = 1;
            n->async_busy = 0;
            n->async_since = 0;
            q_clear(&n->async_q);
        }
    if (g_ctx_node && g_ctx_node->owner == p) {
        blog_(p->pid, "DEATH context manager cleared");
        g_ctx_node = NULL;
    }
    // 同步交易：等它回覆者收 DEAD_REPLY；它送出的 frame 直接撤。
    for (;;) {
        struct Frame *f = NULL;
        for (struct Frame *x = g_frames; x; x = x->next)
            if (x->to_proc == p || x->from_proc == p) { f = x; break; }
        if (!f) break;
        if (f->to_proc == p && f->from && !f->from->closing &&
            !f->from_proc->dead) {
            blog_(f->from_proc->pid,
                  "DEAD_REPLY sync code=%u target pid=%u died",
                  f->code, p->pid);
            enqueue_directed(f->from,
                             msg_new(SB_R_DEAD_REPLY, NULL, 0,
                                     NULL, 0));
        }
        frame_free(f);
    }
    // 死亡通知：登記在死者 node 上者發 SB_R_DEAD_BINDER；
    // 死者自己登記的直接撤。
    struct DeathReg **dp = &g_deaths;
    while (*dp) {
        struct DeathReg *d = *dp;
        if (d->node->owner == p && d->proc != p && !d->proc->dead) {
            *dp = d->next;
            blog_(d->proc->pid, "DEAD_BINDER cookie=0x%llx owner pid=%u",
                  (unsigned long long)d->cookie, p->pid);
            struct Msg *m = msg_new(SB_R_DEAD_BINDER, &d->cookie,
                                    sizeof d->cookie, NULL, 0);
            if (d->conn && !d->conn->closing)
                enqueue_directed(d->conn, m);
            else
                enqueue_proc(d->proc, m);
            free(d);
        } else if (d->proc == p || d->node->owner == p) {
            *dp = d->next;
            free(d);
        } else {
            dp = &d->next;
        }
    }
}

// 連線拆除（sweep 呼叫）：清佇列、斷 frame/death 的 conn 指標、
// process 全連線斷開視為死亡。
static void conn_teardown(struct Conn *c)
{
    struct Conn **pp = &g_conns;
    while (*pp && *pp != c) pp = &(*pp)->next;
    if (*pp) *pp = c->next;
    // 本連線 stack：服務中的交易呼叫者收 DEAD_REPLY；自己送出
    // 等回覆的交易撤下 stack、reply 之後丟棄（from=NULL）。
    while (c->stack) {
        struct Frame *f = c->stack;
        if (f->delivered == c) {
            struct Conn *caller = f->from;
            int caller_alive = caller && !caller->closing &&
                               !f->from_proc->dead;
            uint32_t code = f->code;
            struct Proc *caller_proc = f->from_proc;
            frame_free(f);
            if (caller_alive) {
                blog_(caller_proc->pid,
                      "DEAD_REPLY sync code=%u serving thread died",
                      code);
                enqueue_directed(caller,
                                 msg_new(SB_R_DEAD_REPLY, NULL, 0,
                                         NULL, 0));
            }
        } else {
            stack_remove(c, f);
            if (f->from == c) f->from = NULL;
        }
    }
    for (struct DeathReg *d = g_deaths; d; d = d->next)
        if (d->conn == c) d->conn = NULL;
    if (c->async_node && c->async_node->async_busy &&
        c->async_gen == c->async_node->async_gen)
        async_release(c->async_node, "conn closed");
    q_clear(&c->dq);
    q_clear(&c->out);
    for (int i = 0; i < c->in_nfds; i++)
        if (c->in_fds[i] >= 0) close(c->in_fds[i]);
    free(c->in_body);
    if (c->fd >= 0) close(c->fd);
    struct Proc *p = c->proc;
    if (p) {
        blog_v(p->pid, "BYE conn closed pump=%d remaining=%d",
              c->is_pump, p->nconn - 1);
        if (--p->nconn <= 0) proc_died(p);
    }
    free(c);
}

static void sweep_closing(void)
{
    for (;;) {
        struct Conn *c;
        for (c = g_conns; c && !c->closing; c = c->next)
            ;
        if (!c) return;
        conn_teardown(c);
    }
}

// ---------------------------------------------------------- 訊息分派

static void handle_msg(struct Conn *c, uint16_t type,
                       const uint8_t *body, uint32_t blen,
                       int *fds, int nfds)
{
    if (type == SB_HELLO) {
        if (c->hello_done || blen < sizeof(struct sb_hello)) {
            blog_(0, "HELLO duplicate/short, ignored");
            return;
        }
        struct sb_hello h;
        memcpy(&h, body, sizeof h);
        c->proc = proc_get(h.pid, h.uid, h.gid);
        c->proc->nconn++;
        c->is_pump = (h.first == 2);
        c->hello_done = 1;
        blog_v(h.pid, "HELLO uid=%u gid=%u first=%u%s", h.uid, h.gid,
              h.first, c->is_pump ? " pump" : "");
        send_direct(c, SB_R_OK, NULL, 0);
        return;
    }
    if (!c->hello_done || !c->proc) {
        blog_(0, "message type=%u before HELLO, closing", type);
        c->closing = 1;
        return;
    }
    struct Proc *p = c->proc;
    switch (type) {
    case SB_SET_CTX_MGR:
        if (g_ctx_node && g_ctx_node->owner != p &&
            !g_ctx_node->owner->dead) {
            int32_t err = -EBUSY;
            blog_(p->pid, "SET_CTX_MGR refused, held by pid=%u",
                  g_ctx_node->owner->pid);
            send_direct(c, SB_R_ERROR, &err, sizeof err);
        } else {
            g_ctx_node = node_get(p, 0, 0);
            g_ctx_node->dead = 0;
            blog_(p->pid, "SET_CTX_MGR ok");
            send_direct(c, SB_R_OK, NULL, 0);
        }
        break;
    case SB_SET_MAX_THREADS:
        if (blen >= 4) memcpy(&p->max_threads, body, 4);
        blog_v(p->pid, "SET_MAX_THREADS %u", p->max_threads);
        break;
    case SB_LOOPER: {
        uint32_t op = 0;
        if (blen >= 4) memcpy(&op, body, 4);
        if (op == 0) {          // REGISTER：扣 SPAWN 賬、started++
            if (!(c->looper & 1)) {
                c->looper |= 1;
                p->started_threads++;
                if (p->requested_threads > 0) p->requested_threads--;
            }
            p->ever_looper = 1;
        } else if (op == 1) {   // ENTER
            c->looper |= 2;
            p->ever_looper = 1;
        } else if (op == 2) {   // EXIT
            c->looper |= 4;
        }
        blog_v(p->pid, "LOOPER op=%u started=%d requested=%d",
              op, p->started_threads, p->requested_threads);
        break;
    }
    case SB_TRANSACT:
        handle_txn(c, 0, body, blen, fds, nfds);
        break;
    case SB_REPLY:
        handle_txn(c, 1, body, blen, fds, nfds);
        break;
    case SB_REF: {
        if (blen < sizeof(struct sb_ref)) break;
        struct sb_ref r;
        memcpy(&r, body, sizeof r);
        if (r.op == SB_REF_RELEASE_BUF ||
            r.op == SB_REF_DECREFS_BUF) {
            blog_v(p->pid, "REF buf op=%u handle=%u (not forwarded)",
                  r.op, r.handle);
            break;
        }
        struct Node *node = handle_lookup(p, r.handle);
        if (!node) {
            blog_(p->pid, "REF op=%u handle=%u unknown node",
                  r.op, r.handle);
            break;
        }
        struct sb_ptr_cookie pc;
        memset(&pc, 0, sizeof pc);
        pc.op = r.op;
        pc.ptr = node->ptr;
        pc.cookie = node->cookie;
        blog_v(p->pid, "REF op=%u handle=%u -> owner pid=%u",
              r.op, r.handle, node->owner->pid);
        enqueue_proc(node->owner,
                     msg_new(SB_R_REF, &pc, sizeof pc, NULL, 0));
        break;
    }
    case SB_REF_DONE:
    case SB_NODE_FREE: {
        struct sb_ptr_cookie pc;
        memset(&pc, 0, sizeof pc);
        if (blen >= sizeof pc) memcpy(&pc, body, sizeof pc);
        blog_v(p->pid, "%s op=%u ptr=0x%llx cookie=0x%llx",
              type == SB_REF_DONE ? "REF_DONE" : "NODE_FREE", pc.op,
              (unsigned long long)pc.ptr,
              (unsigned long long)pc.cookie);
        break;
    }
    case SB_ASYNC_DONE:
        if (c->async_node && c->async_node->async_busy &&
            c->async_gen == c->async_node->async_gen) {
            struct Node *node = c->async_node;
            c->async_node = NULL;
            blog_v(p->pid, "ASYNC_DONE");
            async_release(node, "done");
        } else {
            blog_v(p->pid, "ASYNC_DONE (stale/no slot, ignored)");
            c->async_node = NULL;
        }
        break;
    case SB_DEAD_DONE: {
        uint64_t cookie = 0;
        if (blen >= 8) memcpy(&cookie, body, 8);
        blog_(p->pid, "DEAD_DONE cookie=0x%llx",
              (unsigned long long)cookie);
        break;
    }
    case SB_DEATH: {
        if (blen < sizeof(struct sb_death)) break;
        struct sb_death d;
        memcpy(&d, body, sizeof d);
        struct Node *node = handle_lookup(p, d.handle);
        if (d.op == 0) {
            if (!node) {
                blog_(p->pid, "DEATH request handle=%u unknown",
                      d.handle);
                break;
            }
            struct DeathReg *reg = xcalloc(1, sizeof *reg);
            reg->node = node;
            reg->proc = p;
            reg->conn = c;
            reg->cookie = d.cookie;
            reg->next = g_deaths;
            g_deaths = reg;
            blog_v(p->pid, "DEATH request handle=%u cookie=0x%llx "
                  "owner pid=%u", d.handle,
                  (unsigned long long)d.cookie, node->owner->pid);
            if (node->dead || node->owner->dead) {
                // 登記時已死：立即通知（撤掉剛登記的）
                g_deaths = reg->next;
                enqueue_directed(c, msg_new(SB_R_DEAD_BINDER,
                                            &d.cookie,
                                            sizeof d.cookie,
                                            NULL, 0));
                free(reg);
            }
        } else {
            struct DeathReg **dp = &g_deaths;
            while (*dp) {
                struct DeathReg *reg = *dp;
                if (reg->proc == p && reg->cookie == d.cookie &&
                    (!node || reg->node == node)) {
                    *dp = reg->next;
                    free(reg);
                } else {
                    dp = &reg->next;
                }
            }
            blog_v(p->pid, "DEATH clear handle=%u cookie=0x%llx",
                  d.handle, (unsigned long long)d.cookie);
            enqueue_directed(c, msg_new(SB_R_CLEAR_DEATH_DONE,
                                        &d.cookie, sizeof d.cookie,
                                        NULL, 0));
        }
        break;
    }
    case SB_WAIT:
        if (!conn_deliver_one(c)) c->waiting = 1;
        break;
    case SB_UNWAIT:
        c->waiting = 0;
        break;
    case SB_BYE:
        blog_v(p->pid, "BYE pump=%d", c->is_pump);
        c->closing = 1;
        break;
    default:
        blog_(p->pid, "unknown message type=%u len=%u ignored",
              type, blen);
        break;
    }
}

// -------------------------------------------------------------- 入站

// 讀到 EAGAIN 或一則完整訊息處理完後繼續讀管線中的下一則。
static void conn_readable(struct Conn *c)
{
    while (!c->closing) {
        if (!c->have_hdr) {
            char cbuf[CMSG_SPACE(sizeof(int) * SB_MAXFDS)];
            struct iovec iov = { c->in_hdr + c->in_hdr_got,
                                 sizeof c->in_hdr - c->in_hdr_got };
            struct msghdr mh;
            memset(&mh, 0, sizeof mh);
            mh.msg_iov = &iov;
            mh.msg_iovlen = 1;
            mh.msg_control = cbuf;
            mh.msg_controllen = sizeof cbuf;
            ssize_t n = recvmsg(c->fd, &mh, 0);
            if (n < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) return;
                c->closing = 1;
                return;
            }
            if (n == 0) { c->closing = 1; return; }
            for (struct cmsghdr *cm = CMSG_FIRSTHDR(&mh); cm;
                 cm = CMSG_NXTHDR(&mh, cm)) {
                if (cm->cmsg_level != SOL_SOCKET ||
                    cm->cmsg_type != SCM_RIGHTS) continue;
                int cnt = (int)((cm->cmsg_len - CMSG_LEN(0)) /
                                sizeof(int));
                for (int i = 0; i < cnt; i++) {
                    int fd;
                    memcpy(&fd, CMSG_DATA(cm) +
                           (size_t)i * sizeof(int), sizeof(int));
                    if (c->in_nfds < SB_MAXFDS)
                        c->in_fds[c->in_nfds++] = fd;
                    else
                        close(fd);
                }
            }
            c->in_hdr_got += (size_t)n;
            if (c->in_hdr_got < sizeof c->in_hdr) continue;
            memcpy(&c->cur, c->in_hdr, sizeof c->cur);
            if ((c->cur.flags & SB_F_MAGIC_MASK) != SB_F_MAGIC ||
                c->cur.len < sizeof c->cur || c->cur.len > SB_MAXMSG ||
                c->cur.nfds > SB_MAXFDS) {
                blog_(c->proc ? c->proc->pid : 0,
                      "BAD HEADER len=%u type=%u flags=0x%x, closing",
                      c->cur.len, c->cur.type, c->cur.flags);
                c->closing = 1;
                return;
            }
            if ((int)c->cur.nfds != c->in_nfds)
                blog_(c->proc ? c->proc->pid : 0,
                      "FD count header=%u received=%d type=%u",
                      c->cur.nfds, c->in_nfds, c->cur.type);
            c->have_hdr = 1;
            c->in_body_got = 0;
            uint32_t blen = c->cur.len - (uint32_t)sizeof c->cur;
            c->in_body = blen ? xmalloc(blen) : NULL;
            if (!blen) goto dispatch;
            continue;
        }
        {
            uint32_t blen = c->cur.len - (uint32_t)sizeof c->cur;
            ssize_t n = recv(c->fd, c->in_body + c->in_body_got,
                             blen - c->in_body_got, 0);
            if (n < 0) {
                if (errno == EINTR) continue;
                if (errno == EAGAIN || errno == EWOULDBLOCK) return;
                c->closing = 1;
                return;
            }
            if (n == 0) { c->closing = 1; return; }
            c->in_body_got += (size_t)n;
            if (c->in_body_got < blen) continue;
        }
    dispatch:;
        uint32_t blen = c->cur.len - (uint32_t)sizeof c->cur;
        handle_msg(c, c->cur.type, c->in_body, blen,
                   c->in_fds, c->in_nfds);
        for (int i = 0; i < c->in_nfds; i++)
            if (c->in_fds[i] >= 0) close(c->in_fds[i]);
        c->in_nfds = 0;
        free(c->in_body);
        c->in_body = NULL;
        c->have_hdr = 0;
        c->in_hdr_got = 0;
    }
}

// ---------------------------------------------------------------- main

int main(int argc, char **argv)
{
    if (argc < 2) {
        fprintf(stderr, "usage: %s <socket-path>\n", argv[0]);
        return 2;
    }
    signal(SIGPIPE, SIG_IGN);
    const char *path = argv[1];
    int ls = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (ls < 0) { perror("socket"); return 1; }
    struct sockaddr_un a;
    memset(&a, 0, sizeof a);
    a.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof a.sun_path) {
        fprintf(stderr, "socket path too long\n");
        return 2;
    }
    strcpy(a.sun_path, path);
    unlink(path);
    if (bind(ls, (struct sockaddr *)&a, sizeof a) < 0) {
        perror("bind");
        return 1;
    }
    chmod(path, 0666);              // 客體各 uid 都要連得上
    if (listen(ls, 64) < 0) { perror("listen"); return 1; }
    int fl = fcntl(ls, F_GETFL, 0);
    fcntl(ls, F_SETFL, fl | O_NONBLOCK);
    blog_(0, "binderd ready socket=%s", path);

    long long next_summary = 0;
    for (;;) {
        struct timespec now_ts;
        clock_gettime(CLOCK_MONOTONIC, &now_ts);
        if (now_ts.tv_sec >= next_summary) {
            next_summary = now_ts.tv_sec + 10;
            if (g_txns || g_replies) {
                blog_(0, "binderd summary txns=%llu replies=%llu",
                      g_txns, g_replies);
                // 凍結診斷：未回同步 frame 與排隊中的 process。
                // 0.5.13 場只看得到 txns 停走、看不到卡在哪筆；
                // 年齡 >=10s 的 frame 逐筆印（上限 8 筆），排隊
                // process 印 looper 數（上限 8 個），下一場凍結
                // 直接點名交易與池子狀態。
                long now_s = (long)now_ts.tv_sec;
                int shown = 0, outstanding = 0;
                for (struct Frame *f = g_frames; f; f = f->next) {
                    outstanding++;
                    if (f->since && now_s - f->since >= 10 &&
                        shown < 8) {
                        shown++;
                        blog_(0, "binderd outstanding frame id=%u "
                              "from pid=%u to pid=%u code=%u "
                              "age=%lds delivered=%d",
                              f->id, f->from_proc->pid,
                              f->to_proc->pid, f->code,
                              now_s - f->since,
                              f->delivered != NULL);
                    }
                }
                if (outstanding)
                    blog_(0, "binderd outstanding sync frames=%d",
                          outstanding);
                shown = 0;
                for (struct Proc *p = g_procs; p && shown < 8;
                     p = p->next) {
                    if (p->dead || !p->q.head) continue;
                    shown++;
                    int qn = 0;
                    for (struct Msg *m = p->q.head; m; m = m->next)
                        qn++;
                    blog_(0, "binderd queued pid=%u msgs=%d "
                          "started=%d requested=%d max=%u",
                          p->pid, qn, p->started_threads,
                          p->requested_threads, p->max_threads);
                }
            }
        }
        int nconn = 0;
        for (struct Conn *c = g_conns; c; c = c->next) nconn++;
        struct pollfd *pf = xmalloc(sizeof *pf * (size_t)(nconn + 1));
        struct Conn **pc = xmalloc(sizeof *pc * (size_t)(nconn + 1));
        pf[0].fd = ls;
        pf[0].events = POLLIN;
        pf[0].revents = 0;
        pc[0] = NULL;
        int i = 1;
        for (struct Conn *c = g_conns; c; c = c->next, i++) {
            pf[i].fd = c->fd;
            pf[i].events = POLLIN | (c->out.head ? POLLOUT : 0);
            pf[i].revents = 0;
            pc[i] = c;
        }
        int r = poll(pf, (nfds_t)(nconn + 1), 500);
        if (r < 0) {
            free(pf);
            free(pc);
            if (errno == EINTR) continue;
            perror("poll");
            return 1;
        }
        if (pf[0].revents & POLLIN) {
            for (;;) {
                int fd = accept4(ls, NULL, NULL,
                                 SOCK_NONBLOCK | SOCK_CLOEXEC);
                if (fd < 0) break;
                struct Conn *c = xcalloc(1, sizeof *c);
                c->fd = fd;
                c->next = g_conns;
                g_conns = c;
            }
        }
        for (i = 1; i < nconn + 1; i++) {
            struct Conn *c = pc[i];
            if (c->closing) continue;
            if (pf[i].revents & (POLLIN | POLLHUP | POLLERR))
                conn_readable(c);
            if (!c->closing && (pf[i].revents & POLLOUT))
                conn_flush(c);
            if (pf[i].revents & (POLLHUP | POLLERR) &&
                !(pf[i].revents & POLLIN))
                c->closing = 1;
        }
        free(pf);
        free(pc);
        // 保險絲：one-way 交付後 5 秒未 DONE（buffer 被別線程釋放、
        // DONE 遺失等）強制放行，避免 node 永鎖；generation 已換，
        // 之後遲到的 DONE 會被 stale 檢查擋下。
        {
            long now = (long)time(NULL);
            for (struct Node *n = g_nodes; n; n = n->next)
                if (n->async_busy && n->async_since &&
                    now - n->async_since >= 5 && n->async_q.head)
                    async_release(n, "fuse 5s");
        }
        sweep_closing();
    }
}

// 已知簡化（段 1 後再議）：
// - 無 refcount 計帳：SB_REF 只轉發、SB_REF_DONE/NODE_FREE 只記 log，
//   node/handle 永不回收（process/node 記錄常駐，pid 重用靠 dead 旗
//   與新 Proc 區分）。客體物件壽命靠客體自己的強引用維持。
// - 0.6.0 模型重構（照 AE binderd）：per-thread stack reply 對回、
//   ready-thread generic 投遞、巢狀呼叫直投原呼叫執行緒、
//   SPAWN requested/started 記賬。ctx mgr 仍不發 SPAWN（自寫
//   解析器不認，0.5.14 場實證）。
// - async one-way 逐 node 序列化已實作（第十五輪）：SB_ASYNC_DONE
//   放行下一筆，5 秒保險絲防 DONE 遺失永鎖。
// - directed 訊息不觸發 pump 通知（領取者本來就會 SB_WAIT）；
//   generic 佇列空->有工作時才通知 pump 一次，後續靠 SB_F_MORE。
// - process 死亡以「全連線（含 pump）斷開」判定。
