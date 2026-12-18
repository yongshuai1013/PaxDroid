# N64 虛擬 cred 設計（段 0 第三命令＋段 1 前置）

狀態：設計文件，2026-12-18。對齊現行監督器
`native/n64probe.c`（0.7.37-stage3）：ptrace 全攔、
syscall 入口／出口逐行入誌（`SUP enter`／`SUP exit`）、
不改寫 syscall 號碼、客體 payload 為 raw svc。
本文件定義設計與介面契約；段 0 的 cred 翻面已由
`native/vcred.c` 實作，接點見第 5 節。多行程、執行緒
群組、exec setuid 與 /proc 合成仍屬段 2／段 1 前置。

## 1. 目標與邊界

- 客體行程看到的是監督器狀態表裡的虛擬 cred：
  uid／gid／euid／egid／groups／capabilities／
  seccomp 狀態，整組自洽，授權時整組翻面。
- 宿主行程永遠是 App uid。虛擬 uid 0 只存在於
  客體的答案面，不改變宿主檔案權限、不碰宿主
  真 root、不打宿主內核、不逃沙盒。
- 客體對虛擬檔案的存取權由監督器按虛擬 cred
  判斷（路徑翻譯後的客體樹內），宿主層仍以
  App uid 開檔；兩層判斷不一致時以嚴者為準，
  差異入誌，不假成功。
- 非目標：SELinux 真執法（答案自洽即可，歸
  guest_selinux 形狀）、硬體證明、keybox。

## 2. 狀態表形狀

每客體行程一筆 `vcred`，監督器持有，鍵為宿主
pid（段 2 多行程後改鍵為客體 pid，映射表另案）。

欄位（語義層，非代碼）：

- `uid, gid`：real id。
- `euid, egid`：effective id，權限判斷看這組。
- `suid, sgid`：saved set-id，setuid 語義需要。
- `fsuid, fsgid`：檔案存取 id，安卓客體少用，
  先記帳跟隨 euid／egid。
- `groups[]`：補充群組，長度上限照客體年代
  （安卓 10 為 64，超出截斷並入誌）。
- `cap_effective, cap_permitted, cap_inheritable,
  cap_bounding, cap_ambient`：五組 capability
  位圖，64 位。
- `securebits`、`no_new_privs`：prctl 相關旗標。
- `seccomp_mode`：0 無、1 strict、2 filter；
  客體自認的狀態，宿主真 filter 另計。
- `dumpable`：prctl PR_SET_DUMPABLE 記帳值。
- `selinux_context`：字串標籤，翻面時跟著換，
  答案面歸 SELinux 格，本表只存當前值。

### 2.1 出生預設值

- 探針客體（段 0 第三命令）：uid=gid=euid=egid=
  suid=sgid=1000（system 形狀），groups={1000}，
  cap 全零，seccomp_mode=0，no_new_privs=0。
  選 1000 不選 0：第三命令要驗「setuid(0) 後
  getuid 答 0」的翻面，出生即 0 驗不到東西。
- 段 2 客體服務：出生值由宿主編排按服務指定
  （init.rc 的 user／group 形狀），不寫死在本表。
- App 行程：uid 為客體 appId 形狀（10xxx 起），
  由 zygote 分叉時監督器按 package 映射填入，
  屬段 2。

### 2.2 fork／clone／exec 繼承

- fork／clone（無 CLONE_THREAD）：子行程複製
  父 vcred 全表，之後獨立演化。
- clone 帶 CLONE_THREAD：同 thread group 共用
  一份 vcred（Linux cred 是 per-thread 但
  setuid 族會同步同組執行緒，見第 7 節雷）。
  實作形狀：vcred 以 thread group 為單位持有，
  個別執行緒只存指標；per-thread 差異（如
  seccomp）另表，段 2 再分。
- execve／execveat：vcred 保留；若目標檔在
  客體樹內標 setuid／setgid 位，euid／egid
  改為檔案虛擬擁有者，suid／sgid 同步，
  cap 按 file capability 規則重算（段 1 先只做
  setuid 位，file cap 記帳不執法）。
  no_new_privs=1 時 setuid 位與 file cap 失效，
  euid 不變，入誌標記。
- 行程退出：vcred 釋放；殭屍期間保留供
  /proc 合成讀取，reap 後刪。

## 3. 攔截點清單

原則照現行形狀：入口停記參數、出口停答值；
不改 syscall 號碼跳過（arm64 regs[8] 非
syscallno，PaxVM 2026-11-05 定案）。宿主真
syscall 照跑但結果被出口覆寫，或入口改參數
使其無害；兩者擇一在下表逐項註明。
errno 形狀：出口 x0 寫負 errno（-EPERM 等），
客體 libc 自行翻 errno；raw svc 客體直接讀負值。

### 3.1 讀取族（出口答值，宿主結果丟棄）

arm64 號碼：getuid 174、geteuid 175、getgid 176、
getegid 177、getgroups 158。

- getuid／geteuid／getgid／getegid：出口 x0
  覆寫為表內對應值。永不失敗。
- getgroups(size, list)：size=0 時出口答群組數；
  size 不足答 -EINVAL；足夠時把 groups 寫入
  客體 list 指標（process_vm_writev，照 uname
  出口寫法），出口答實際個數。list 指標入口
  停時記下，照 pending_uname_ptr 形狀。

### 3.2 setuid 族（入口記參數，出口答成敗）

arm64 號碼：setuid 146、setgid 144、setreuid 145、
setregid 143、setresuid 147、setresgid 149、
setfsuid 151、setfsgid 152、setgroups 159。

語義照 Linux man page，不自創：

- 虛擬 euid=0（特權）時：setuid(u) 設
  uid=euid=suid=u；setgid 同形。cap_effective
  隨 uid 離開 0 清零、回到 0 恢復 permitted
  （照內核規則，段 1 前先記帳）。
- 非特權時：setuid(u) 僅 u 等於 uid／euid／
  suid 任一才准，只改 euid；否則 -EPERM，
  表不動。setreuid／setresuid 逐欄同判，
  參數 -1 表示該欄不變。
- 段 0 探針例外：第 6 節要求出生 1000 的探針能
  `setuid(0)` 成功，與一般 Linux 非特權規則不同。
  因此僅對「uid/euid/suid 均為 1000、permitted cap
  為零、no_new_privs=0」的初始探針狀態允許翻到 0。
  這是客體答案面的测试开关，不改变宿主权限；段 2
  服務出生值不同，不會命中此分支。
- setgroups：特權才准整組換；非特權 -EPERM。
  個數超上限 -EINVAL。
- setfsuid／setfsgid：回傳舊值，准入條件同
  setuid 族；段 0 可只記帳答舊值。
- 宿主真 setuid 呼叫結果一律丟棄，出口按
  虛擬判斷答 0 或負 errno。入口不改參數：
  宿主以 App uid 呼叫 setuid 必失敗且無副作用，
  這正是要的形狀；若日後宿主形狀改變，
  入口改參數為無害值，契約不變。

### 3.3 capabilities（capget 90／capset 91）

- capget(hdr, data)：出口按表填 data 三組
  （effective／permitted／inheritable），
  hdr version 不認答 -EINVAL 並回填支援版本。
- capset：特權或同 uid 規則照 man page；
  段 1 前可只記帳：准入判斷照表、成功改表、
  失敗 -EPERM，不碰宿主真 cap。

### 3.4 prctl 相關（167）

只攔 cred 相關 option，其餘放行宿主：

- PR_SET_NO_NEW_PRIVS／PR_GET_NO_NEW_PRIVS：
  記帳答值；set 後不可清，清答 -EINVAL。
- PR_SET_DUMPABLE／PR_GET_DUMPABLE：記帳。
- PR_CAPBSET_READ／PR_CAPBSET_DROP：讀答
  bounding 位；drop 特權才准，改表。
- PR_SET_SECUREBITS／PR_GET_SECUREBITS：記帳，
  非特權改鎖定位答 -EPERM。
- PR_SET_NAME 等非 cred option 不攔。

### 3.5 不攔清單（明確放行，避免誤傷）

getpid／gettid／getppid（客體 pid 映射屬段 2，
段 0 答宿主值並在判準註明）、umask（宿主值
即客體值，段 2 再分）、getrlimit 族。

## 4. 入誌格式

照現行 `SUP` 行形狀擴充，不改既有行：

- 入口／出口行不變：`SUP enter <nr> <name> ...`、
  `SUP exit <nr> <name> ret=<v>`；nr_name 表
  補上第 3 節號碼。
- cred 事件專行，翻面與拒絕各一行：
  `SUP cred setuid req=<u> before=<uid>/<euid>
  after=<uid>/<euid> rc=<0|-errno>`
  getuid 族不逐次專行（量大），只靠 enter/exit。
- verdict 行擴充一欄：`SUP verdict uname=<0|1>
  openat=<0|1> cred=<0|1> exit=<code> stops=<n>
  PASS|FAIL`。Java 側副標照抄 verdict 行，
  不需改殼。

## 5. 與 n64probe 主迴圈的接點（介面契約）

以下為簽名層級契約，實作由永帥補。型別沿用
現行 `struct guest_regs` 與 pid_t。

- 初始化：`void vcred_init(pid_t pid)`——主迴圈
  fork 後、首次 PTRACE_SYSCALL 前呼叫，填
  2.1 出生值。段 2 多行程時改為每行程出生
  呼叫，簽名加出生參數另案。
- 入口分派：`int vcred_on_entry(pid_t pid,
  struct guest_regs *r)`——on_syscall_entry 內
  openat／uname 分派之後呼叫。回傳約定：
  0＝非 cred syscall、主迴圈照舊；
  1＝已記 pending 參數、出口要答。
  pending 形狀照 pending_uname_ptr：單行程
  探針用靜態 pending 即可，段 2 改 per-pid。
- 出口分派：`int vcred_on_exit(pid_t pid,
  struct guest_regs *r)`——on_syscall_exit 內
  uname 答值之後、pending_nr 清除之前呼叫。
  回傳 1 表示已覆寫 x0 並完成 set_regs，
  主迴圈不再碰回傳值；0 表示未處理。
  專行入誌（第 4 節）在本函數內印。
- 判定旗標：`int vcred_saw_roundtrip(void)`——
  第三命令往返全對才回 1，主迴圈 verdict
  行讀它填 cred 欄。判定條件見第 6 節，
  不靠客體自報。
- 釋放：`void vcred_fini(pid_t pid)`——客體
  退出後呼叫，清表。
- 上述介面已實作於 `native/vcred.{h,c}`；`nr_name`
  與主迴圈接線位於 `native/n64probe.c`。vcred 記憶體
  讀寫由 n64probe 注入，`vcred_on_exit` 回傳 1 後由
  主迴圈在客體恢復前完成 `set_regs`。
- 額外介面：`vcred_on_sigsys(pid)` 在主迴圈收到
  SIGSYS 時清懸空 pending；`vcred_set_memory()` 注入
  客體記憶體讀寫回呼，使 cred 語意可在宿主側離線測試。

## 6. 探針第三命令判準

客體 payload 加第三命令（raw svc，照現行
兩命令形狀，Pax 可代寫客體側）：

1. getuid／geteuid：預期 1000／1000。
2. setuid(0)：預期回 0。
3. getuid／geteuid：預期 0／0。
4. setgid(0) 後 getgid：預期 0。
5. setuid(1000) 後 getuid：預期 1000
   （特權離開後 suid 形狀照 3.2）。
6. 非特權拒絕格：setuid(12345) 預期 -EPERM，
   且 getuid 仍 1000。

客體印行形狀：`GUEST cred uid0=<v> setuid0=<rc>
uid1=<v> gid1=<v> uid2=<v> deny=<rc>`，
任一格不符印 `GUEST FAIL cred` 並計 fails。
監督器側 vcred_saw_roundtrip 判定：步驟 2、5
成功且步驟 6 拒絕，三者入誌齊全才回 1。
PASS 條件：uname=1、openat=1、cred=1、
exit=0，四者全中；缺一 FAIL，verdict 行
逐欄可讀，不靠總評猜。

## 7. 一致性面與已知落差

- /proc/self/status：合成答案的 Uid／Gid 四欄
  （real／effective／saved／fs）與 CapInh／
  CapPrm／CapEff／CapBnd／CapAmb 必須讀同一張
  vcred 表現編，不許寫死。NoNewPrivs、Seccomp
  欄同源。段 0 探針不讀 /proc，此格段 1
  supercall 判準前補齊，歸 guest_proc 形狀。
- stat 檔案擁有者：客體樹檔案宿主擁有者是
  App uid，fstatat／statx 出口的 st_uid／st_gid
  要映射為虛擬擁有者（導入時記的擁有者表，
  無紀錄預設 0／0 系統檔、1000／1000 資料檔）。
  段 0 不做，落差已知：客體 stat build.prop
  會看到宿主 app uid 形狀。歸段 2 路徑翻譯
  擴充，與 per-app 視圖同批。
- /proc/self/loginuid、sessionid：合成 1000／
  固定值即可，段 1 再對。
- binder sender uid：段 2 binderd 填虛擬值，
  本表是其資料源，介面屆時加唯讀查詢。

## 8. 已知雷

- arm64 syscallno：regs[8]（x8）是客體傳入的
  號碼、不是 ptrace 的 syscallno 欄位；改 x8
  跳過 syscall 不可靠（PaxVM 定案）。本設計
  全程入口記參數、出口覆寫 x0，不碰 x8。
- SIGSYS 抑制：客體若自裝 seccomp filter，
  被擋 syscall 會送 SIGSYS；監督器主迴圈現行
  形狀是信號照送客體。cred 族若被客體 filter
  擋下，出口停不會來，pending 會懸空——
  處理約定：收到 SIGSYS 且有 pending cred 時，
  清 pending、入誌 `SUP cred sigsys dropped`，
  信號照送，不假答。段 1 客體 seccomp 形狀
  定案後再議攔截層代裝 filter。
- 出口覆寫時機：必須在出口停、客體恢復執行
  前完成 x0 覆寫與 set_regs；getgroups／
  capget 寫客體記憶體同理，指標以入口停記下
  的為準，客體在 syscall 期間改不了自己的
  暫存器，但多執行緒共用記憶體的 TOCTOU
  段 2 再防。
- 多執行緒 cred：Linux setuid 族對同 thread
  group 有同步語義（setuid 會改全組）。vcred
  以 thread group 為單位（2.2）即為此；探針
  單執行緒驗不到，段 2 zygote 多執行緒場判
  要專格驗：任一執行緒 setuid 後全組 getuid
  一致。
- libc uid 快取：bionic 部分版本快取 getuid
  結果，客體 payload 用 raw svc 繞開（現行
  形狀已如此）；段 2 真客體二進制若讀到舊值，
  先查快取再懷疑本表。

## 9. 段 0 驗證

- `tests/vcred_test.c` 以注入的記憶體後端測 cred
  語意，不依賴 Android／arm64；CI 的 `vcred-test`
  以 `-Wall -Wextra -Werror` 編譯並執行。
- 實機 n64probe 的 PASS 仍以第 6 節四欄為準：
  uname、openat、cred 全為 1，且 exit=0。宿主單元
  測試通過不能替代實機 ptrace 往返判定。
