package agent

import (
	"crypto/sha256"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"time"

	"frpeasy/internal/shared"
)

// FrpcManager 负责 frpc 二进制的动态拉取、配置生成与子进程保活。
type FrpcManager struct {
	binDir  string
	cfgDir  string
	mu      sync.Mutex
	cmd     *exec.Cmd
	hash    string // 当前生效配置哈希，用于判断是否需要重启
	running bool
	// applied 最近一次真正写进 frpc.toml 的传输配置摘要（shared.TransportSummary）。
	//
	// 面板要回答"设置改了，客户端生效了没有"，唯一的可信来源是客户端自己
	// 报告它实际写了什么 —— 面板只看自己的设置项是自欺欺人：配置要经心跳
	// 下发、由 agent 重写文件并重启 frpc 才真的生效，中间任何一步失败，
	// 界面上都看不出来。这里记录的是"已落盘并启动"的那一刻的值。
	applied string

	pullCooldownUntil time.Time // 拉取失败后的冷却截止时间
	lastPullErr       error

	// panelBase 面板地址。安装时选了「面板」源就用它取 frpc（/api/frpc/bin/…）。
	panelBase string

	// list 面板下发的源列表（有序候选），每轮配置刷新。
	//
	// 放在配置里而不是安装命令里：写进 systemd unit 后，面板改设置就得重装
	// 所有客户端才生效。每轮下发则改完立刻对全站生效。
	//
	// 每一项可能是 panel（经面板中继）或某个镜像前缀（自己去取），
	// 两种都只是"从哪儿拿这个文件"，版本与内容始终由面板决定。
	list []shared.Source

	// sourceMode 下载策略（面板下发）：auto = 本地临时测速排优；manual = 按 list 顺序。
	sourceMode string

	// rank 本地排优缓存。与 m.mu 分开：测速要几秒，
	// 不能占着配置下发与心跳要用的那把锁。
	rank *rankState

	// reportFn 上报排优/下载事件（由 Client 注入，指向面板）。
	reportFn func(SourceEvent)

	// lastSource / lastNote 最近一次真正生效的来源与失败明细，随心跳上报，
	// 让界面能回答「这台机器最后是从哪儿拿到的、为什么没走首选」。
	lastSource shared.Source
	lastNote   string
}

// SetPanelBase 设置面板地址（由 NewClient 注入）。
func (m *FrpcManager) SetPanelBase(base string) {
	m.mu.Lock()
	m.panelBase = strings.TrimRight(strings.TrimSpace(base), "/")
	m.mu.Unlock()
}

// SetSources 应用面板下发的源列表（每轮配置更新时调用）。
//
// 空列表退回「仅面板」：那是唯一在纯内网也成立的选择，绝不能因为
// 一次配置为空就让客户端去够 github.com。
func (m *FrpcManager) SetSources(list []shared.Source, mode string) {
	if len(list) == 0 {
		list = []shared.Source{{Kind: shared.SourcePanel}}
	}
	m.mu.Lock()
	changed := shared.FormatSources(m.list) != shared.FormatSources(list) ||
		m.sourceMode != mode
	m.list = list
	m.sourceMode = mode
	if changed {
		// 候选集或策略变了，上一次排出来的顺序立即作废：
		// 继续用它等于拿旧列表的结果去指导新列表，可能出现"排序里有已删掉的源"。
		m.rank = &rankState{}
	}
	m.mu.Unlock()
}

// SetReporter 注入事件上报函数（Client 构造后调用）。
func (m *FrpcManager) SetReporter(fn func(SourceEvent)) {
	m.mu.Lock()
	m.reportFn = fn
	m.mu.Unlock()
}

// Sources 当前要尝试的源顺序（自更新复用同一套判断，避免两处走法不一致）。
func (m *FrpcManager) Sources() []shared.Source {
	m.mu.Lock()
	defer m.mu.Unlock()
	if len(m.list) == 0 {
		return []shared.Source{{Kind: shared.SourcePanel}}
	}
	return append([]shared.Source(nil), m.list...)
}

// LastFetch 最近一次取二进制的生效来源与失败明细。
// 生效来源用 token 表示（panel / github / 前缀），空串表示一次都没成功过。
func (m *FrpcManager) LastFetch() (source, note string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.lastSource.Token(), m.lastNote
}

// resolveFrpcAsset 解析 frp 发布资产地址（可注入，测试里替换掉真实网络请求）。
//
// 与面板侧 resolveFRPAsset 同一做法：把网络边界做成变量，
// 单元测试才有办法覆盖「走镜像」这条路径而不真的出网。
var resolveFrpcAsset = shared.FRPAssetURL

// pullRetryCooldown 拉取失败后等待多久再重试，避免疯狂重下几十 MB。
const pullRetryCooldown = 60 * time.Second

// frpcKeepaliveSeconds TCP keepalive 间隔（秒），写进 transport.dialServerKeepalive。
//
// 只对 frpc 拨出的连接生效（控制连接 + 所有 work 池连接）。控制连接本来就有
// 30 秒的应用层心跳，所以真正需要它的是**空闲的池连接** —— 那些连接平时没有
// 任何数据往来，NAT 一回收就变成"两端都以为活着"的黑洞。
const frpcKeepaliveSeconds = 30

func NewFrpcManager(dataDir string) *FrpcManager {
	return &FrpcManager{
		binDir: filepath.Join(dataDir, "bin"),
		cfgDir: filepath.Join(dataDir, "frpc"),
		rank:   &rankState{},
	}
}

func (m *FrpcManager) binaryPath() string {
	// 环境变量优先：Android 上应用数据目录不可执行（W^X），frpc 必须由 APK 内置、
	// 从 nativeLibraryDir 运行。此时 agent 不需要（也不允许）自己下载 frpc。
	if p := strings.TrimSpace(os.Getenv("FRPEASY_FRPC")); p != "" {
		return p
	}
	return filepath.Join(m.binDir, "frpc"+shared.ExeSuffix())
}

func (m *FrpcManager) versionPath() string {
	return filepath.Join(m.binDir, "frpc.version")
}

// pidPath 记录当前运行的 frpc PID。
//
// 用途是启动时自愈：agent 被 SIGKILL（Linux 上没有 Pdeathsig 兜底）之后，
// frpc 会作为孤儿继续连 frps —— 面板显示隧道 online、客户端显示 offline。
// 下次 agent 起来时按这个 PID 把上一代残留收掉，不需要人工干预。
//
// 只在 PID 还活着、且它的可执行文件确实是我们这个 frpc 时才动它：
// 裸 PID 会复用，直接 kill 有可能杀掉无关进程。
func (m *FrpcManager) pidPath() string {
	return filepath.Join(m.frpcRunDir(), "frpc.pid")
}

func (m *FrpcManager) frpcRunDir() string {
	return filepath.Join(m.binDir)
}

// killStray 收掉上一代遗留的 frpc 进程。agent 启动时调用一次。
func (m *FrpcManager) killStray() {
	raw, err := os.ReadFile(m.pidPath())
	if err != nil {
		return
	}
	pid := 0
	if _, err := fmt.Sscanf(strings.TrimSpace(string(raw)), "%d", &pid); err != nil || pid <= 0 {
		_ = os.Remove(m.pidPath())
		return
	}
	// 自己还活着就不能杀（理论上不会发生：启动时还没起 frpc）
	if pid == os.Getpid() {
		_ = os.Remove(m.pidPath())
		return
	}
	if !pidAlive(pid) {
		_ = os.Remove(m.pidPath())
		return
	}
	if !pidLooksLikeFrpc(pid, m.binaryPath()) {
		// PID 被别的进程复用了：不能杀，只清掉过期的记录。
		log.Printf("[agent] frpc.pid 指向的进程 %d 不是本目录的 frpc，跳过清理（PID 可能已被复用）", pid)
		_ = os.Remove(m.pidPath())
		return
	}
	if err := killPID(pid); err != nil {
		log.Printf("[agent] 清理上一代残留 frpc（pid %d）失败: %v", pid, err)
		return
	}
	log.Printf("[agent] 已清理上一代残留的 frpc 进程（pid %d）", pid)
	_ = os.Remove(m.pidPath())
}

// writePID 记录刚启动的 frpc PID（尽力而为，失败不影响运行）。
func (m *FrpcManager) writePID(pid int) {
	_ = os.WriteFile(m.pidPath(), []byte(fmt.Sprintf("%d\n", pid)), 0o644)
}

// clearPID 在 frpc 正常停止后清掉记录。
func (m *FrpcManager) clearPID() {
	_ = os.Remove(m.pidPath())
}

// CurrentVersion 返回当前本地 frpc 的真实版本号。
func (m *FrpcManager) CurrentVersion() string {
	if b, err := os.ReadFile(m.versionPath()); err == nil {
		v := strings.TrimSpace(string(b))
		if v != "" {
			return v
		}
	}
	bin := m.binaryPath()
	if _, err := os.Stat(bin); err == nil {
		out, err := exec.Command(bin, "-v").Output()
		if err == nil {
			v := strings.TrimSpace(string(out))
			if v != "" {
				_ = os.WriteFile(m.versionPath(), []byte(v), 0o644)
				return v
			}
		}
		return "ready"
	}
	return ""
}

// EnsureBinary 确保 frpc 二进制存在且版本匹配，否则从 GitHub（可经镜像）拉取。
// 失败后退避 pullRetryCooldown，避免每轮心跳都重新拉一遍几十 MB。
func (m *FrpcManager) EnsureBinary(version string) (string, error) {
	// 内置 frpc：直接用，不下载、不比对版本。
	// APK 里的这份版本由 CI 固定，面板升级 frp 版本时需要在 CI 里同步改。
	if p := strings.TrimSpace(os.Getenv("FRPEASY_FRPC")); p != "" {
		if st, err := os.Stat(p); err == nil && !st.IsDir() {
			return p, nil
		}
		return "", fmt.Errorf("内置 frpc 不存在或不可用：%s", p)
	}
	cur := m.CurrentVersion()
	bin := m.binaryPath()
	_, statErr := os.Stat(bin)
	if statErr == nil {
		// 版本匹配检查：latest 或未指定时复用；指定版本匹配时复用
		match := version == "" || version == "latest" || version == cur ||
			strings.TrimPrefix(version, "v") == strings.TrimPrefix(cur, "v")
		if match {
			return bin, nil
		}
	}
	m.mu.Lock()
	if time.Now().Before(m.pullCooldownUntil) {
		err := m.lastPullErr
		m.mu.Unlock()
		if err == nil {
			err = fmt.Errorf("frpc 拉取冷却中")
		}
		return "", err
	}
	panelBase := m.panelBase
	m.mu.Unlock()

	// 顺序由策略决定：manual 用面板下发的顺序；auto 先在本地测一遍再排。
	// 放在锁外：测速要几秒，占着锁会把心跳与配置下发一起拖住。
	order := m.orderedFor(frpcTarget(version))

	// 按来源链依次尝试，**每次失败的明细都留着**。
	//
	// 这里允许回退（面板设置里可以配成 panel,git 这种组合），但与早期那条
	// "面板取不到就偷偷直连 GitHub"不是一回事：那次回退完全不留痕迹，
	// 日志里看不出走了哪条。现在每个失败都进 note，随心跳上报，
	// 界面上直接显示「实际用的是 Git，因为面板超时」—— 回退可见就不算静默。
	//
	// 两条路都只负责"把文件弄到手"：用哪个版本仍由面板的 frp_version 决定，
	// 端口和配置也是面板下发的，客户端自己换个 frpc 版本只会连不上。
	var notes []string
	for _, src := range order {
		var (
			dst string
			err error
		)
		start := time.Now()
		if src.IsPanel() {
			if panelBase == "" {
				err = fmt.Errorf("还没有面板地址，无法获取 frpc（agent 尚未成功拉取过一次配置）")
			} else {
				dst, err = m.downloadFromPanel(panelBase)
			}
		} else {
			dst, err = m.downloadFromUpstream(src, version)
		}
		elapsed := time.Since(start).Milliseconds()
		ev := SourceEvent{
			Kind:      "download",
			What:      "frpc",
			Source:    src.Token(),
			OK:        err == nil,
			ElapsedMs: elapsed,
		}
		if err != nil {
			ev.Error = err.Error()
		}
		m.report(ev)

		if err == nil {
			note := rankNote(order, src, notes)
			m.mu.Lock()
			m.lastSource = src
			m.lastNote = note
			m.mu.Unlock()
			if note != "" {
				fmt.Println("[agent] frpc 已从 " + src.Label() + " 取到（" + note + "）")
			}
			return dst, nil
		}
		notes = append(notes, src.Label()+"："+err.Error())
	}

	labels := make([]string, 0, len(order))
	for _, s := range order {
		labels = append(labels, s.Label())
	}
	err := fmt.Errorf("frpc 拉取失败（依次尝试 %s）：%s",
		strings.Join(labels, " → "), strings.Join(notes, "；"))
	m.mu.Lock()
	m.pullCooldownUntil = time.Now().Add(pullRetryCooldown)
	m.lastPullErr = err
	m.lastSource = shared.Source{}
	m.lastNote = strings.Join(notes, "；")
	m.mu.Unlock()
	return "", err
}

// downloadFromUpstream 直接从 frp 的发布源（可经镜像）取 frpc。
//
// 只在安装时选了 --source git 时使用：面板出口带宽是所有客户端共享的，慢的时候
// 让客户端自己去 CDN 取要快得多。代价是这台机器必须能出网。
//
// 解包到 binDir 下的临时子目录再改名，而不是原地解压：直接解会留下一个
// frpc_<ver>_<os>_<arch>/ 中间目录，且多平台并行时可能互相覆盖。
func (m *FrpcManager) downloadFromUpstream(src shared.Source, version string) (string, error) {
	if err := os.MkdirAll(m.binDir, 0o755); err != nil {
		return "", err
	}
	keyword := shared.PlatformKeyword(runtime.GOOS, runtime.GOARCH)
	url, tag, err := resolveFrpcAsset(shared.FRPRepo, version, keyword, "")
	if err != nil {
		return "", fmt.Errorf("解析 frp 资源失败（%s，版本 %q）：%w", keyword, version, err)
	}
	tmpDir, err := os.MkdirTemp(m.binDir, ".frpcext-*")
	if err != nil {
		return "", err
	}
	defer os.RemoveAll(tmpDir)
	extracted, err := shared.DownloadAndExtract(src.Apply(url), tmpDir, "frpc")
	if err != nil {
		return "", fmt.Errorf("下载 %s 失败：%w", url, err)
	}
	dst := m.binaryPath()
	if err := m.replaceBinary(extracted); err != nil {
		return "", fmt.Errorf("保存 frpc 失败：%w", err)
	}
	_ = os.Chmod(dst, 0o755)
	_ = os.WriteFile(m.versionPath(), []byte(tag), 0o644)
	return dst, nil
}

// downloadFromPanel 从面板取 frpc 裸二进制。
//
// 面板返回的是可执行文件本身（不是压缩包），所以这里不用解包；但必须做一次
// 基本校验 —— 502 的错误文本、反代登录页 HTML 都可能被原样存成"frpc"，
// 那种文件执行时报 exec format error，排查方向会被彻底带偏。
// replaceBinary 把下载好的文件放到最终位置。
//
// **必须先停掉正在运行的 frpc 再换**（Windows 上尤其）：正在运行的 exe 句柄被占用，
// os.Rename 直接返回 ACCESS_DENIED。原来没有这一步，表现为
// 「面板上改了 frp 版本，客户端永远还是旧版本」——而且下载、校验全成功，
// 只在最后一步静默失败，重试 60 秒一次也没用，因为每次都会撞同一个句柄。
//
// 只有下载与校验都通过了才会走到这里，所以停旧进程不会让一次失败的下载
// 白白断掉现有隧道。
func (m *FrpcManager) replaceBinary(src string) error {
	dst := m.binaryPath()
	if err := os.Rename(src, dst); err == nil {
		return nil
	}
	// 换不动，多半是目标正在运行。停掉再等句柄释放（Kill 是异步的）。
	m.Stop()
	var lastErr error
	for i := 0; i < 20; i++ {
		time.Sleep(100 * time.Millisecond)
		if err := os.Rename(src, dst); err == nil {
			return nil
		} else {
			lastErr = err
		}
	}
	return fmt.Errorf("替换 frpc 失败（旧进程可能仍占用 %s）：%w", dst, lastErr)
}

func (m *FrpcManager) downloadFromPanel(base string) (string, error) {
	u := base + "/api/frpc/bin/" + runtime.GOOS + "/" + runtime.GOARCH
	if err := os.MkdirAll(m.binDir, 0o755); err != nil {
		return "", err
	}
	tmp := filepath.Join(m.binDir, "frpc.part")
	_ = os.Remove(tmp)
	defer os.Remove(tmp)

	client := &http.Client{Timeout: 10 * time.Minute}
	resp, err := client.Get(u)
	if err != nil {
		return "", fmt.Errorf("面板取 frpc 失败: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		msg, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		return "", fmt.Errorf("面板取 frpc 返回 %d：%s", resp.StatusCode, strings.TrimSpace(string(msg)))
	}
	f, err := os.Create(tmp)
	if err != nil {
		return "", err
	}
	n, copyErr := io.Copy(f, resp.Body)
	closeErr := f.Close()
	if copyErr != nil {
		return "", copyErr
	}
	if closeErr != nil {
		return "", closeErr
	}
	// 各平台 frpc 都在 10MB 以上；小于 1MB 必然是错误页或被截断
	const minFrpcSize = 1 << 20
	if n < minFrpcSize {
		return "", fmt.Errorf("面板返回的 frpc 只有 %d 字节，疑似错误页或内容被截断", n)
	}
	dst := m.binaryPath()
	_ = os.Chmod(tmp, 0o755)
	if err := m.replaceBinary(tmp); err != nil {
		return "", fmt.Errorf("保存 frpc 失败: %w", err)
	}
	// 面板知道这份文件的版本，写在响应头里；有就记下，省掉一次 `frpc -v` 探测
	if v := strings.TrimSpace(resp.Header.Get("X-FRPC-Version")); v != "" {
		_ = os.WriteFile(m.versionPath(), []byte(v), 0o644)
	}
	return dst, nil
}

// AppliedTransport 返回最近一次真正落盘并启动的传输配置摘要（空 = 还没起过 frpc）。
func (m *FrpcManager) AppliedTransport() string {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.applied
}

// transportSummary 把下发的传输参数折算成「实际会出现在 frpc.toml 里的值」。
//
// nil 的语义必须折算成具体值，不能报 -1：面板没下发（老面板）时我们**不写**
// 这些键，而 frp 对 tcpMux 的默认是 true、压缩按我们自己的历史默认开启，
// 所以报 1 才与事实一致；否则面板会永远显示"客户端未生效"的假告警。
// poolCount 只在 mux 关闭时才会写进配置，开着 mux 时必然是 0。
func transportSummary(cfg shared.AgentConfig) string {
	mux := 1
	if cfg.TCPMux != nil && !*cfg.TCPMux {
		mux = 0
	}
	pool := 0
	if mux == 0 && cfg.PoolCount > 0 {
		pool = cfg.PoolCount
	}
	comp := 1
	if cfg.Compression != nil && !*cfg.Compression {
		comp = 0
	}
	return shared.TransportSummary(mux, pool, comp, cfg.TransportProtocol)
}

// GenerateConfig 依据面板下发的配置生成 frpc.toml，返回路径与配置哈希。
// 必须是 frp >= 0.52 的 toml 语法：顶层驼峰键 + [[proxies]] 数组，
// 旧版 INI 的 [common]/[xxx] 段在 .toml 中会被解析失败。
func (m *FrpcManager) GenerateConfig(cfg shared.AgentConfig) (string, string, error) {
	if err := os.MkdirAll(m.cfgDir, 0o755); err != nil {
		return "", "", err
	}
	var b strings.Builder
	fmt.Fprintf(&b, "serverAddr = %q\nserverPort = %d\n\nauth.method = \"token\"\nauth.token = %q\n",
		hostOf(cfg.FRPSAddr), portOf(cfg.FRPSAddr), cfg.FRPSToken)
	// loginFailExit 默认是 true —— frpc 首次登录失败就直接退出进程。
	// 这会导致：面板一停 frps，客户端上的 frpc 十几秒内自杀，之后只能靠
	// agent 每 15s 的配置轮询把它重新拉起（拉起后连不上又退出，反复循环），
	// 于是用户看到"关了再开，隧道半天不重连"。
	// 设为 false 后 frpc 常驻、自己带退避重连，frps 一起来 2s 内就恢复
	// （已用隔离实验实测：停 60s 期间 frpc 存活，重启后 2s 内端口重新可连）。
	b.WriteString("loginFailExit = false\n")
	// 传输层：值来自面板，**不要在这里写死**。
	//
	// tcpMux 必须与 frps 一致：面板在 frps.toml 里改了，这里也必须跟着改，
	// 否则握手后被服务端直接断开，客户端只看到 `connect to server error: EOF`。
	// nil 表示面板没下发（老面板），此时保持 frp 的历史默认（开），
	// 这样"面板升级"本身不会让任何现有隧道掉线。
	// 底层传输协议：空 / "tcp" 就是不写（走 frp 默认直连）。
	// 只有面板明确要求穿过 CDN 时才写 websocket/wss —— 一旦写错，客户端会
	// 去拿 HTTP Upgrade 连一个纯 TCP 端口，报错是 "EOF"，很难反查。
	if p := strings.TrimSpace(cfg.TransportProtocol); p != "" && p != "tcp" {
		fmt.Fprintf(&b, "transport.protocol = %q\n", p)
	}
	if cfg.TCPMux != nil {
		fmt.Fprintf(&b, "transport.tcpMux = %t\n", *cfg.TCPMux)
		// poolCount 只在 mux 关闭时有意义：开着 mux 时 frp 会忽略它，
		// 写进配置只会让后来看文件的人以为它在生效。
		if !*cfg.TCPMux && cfg.PoolCount > 0 {
			fmt.Fprintf(&b, "transport.poolCount = %d\n", cfg.PoolCount)
			// 池连接必须显式保活，否则会变成"假在线"的黑洞。
			//
			// 实测（2026-10-29，线上 47.74.8.125 + 家用 NAT 后的 Windows 客户端）：
			// poolCount=32 时 frpc 预建 32 条空闲 work conn，NAT 设备会静默回收
			// 长时间无流量的表项；但 frpc 与 frps 两端都仍认为它们是 established。
			// 于是 frps 从池里取到死连接时，数据写进去就消失了 —— 没有 RST、
			// 没有错误日志，用户在客户端等到超时。
			//
			// 当时的现场：frpc 侧 25 条 established、frps 侧只剩 7 条；
			// 并发 12 个请求，5 个 0.8 秒返回、**7 个卡到 10 秒超时**。
			// 这就是"隧道时快时极慢、网页一格一格加载"的根因。
			//
			// 30 秒的策略：NAT 空闲表项超时通常 5~30 分钟，最短的也有 60~120 秒，
			// 30 秒能保证表项始终有流量经过。代价是每 30 秒 32 个 40 字节的
			// keepalive 包（约 1KB/分钟），可以忽略。
			// 键名以官方文档为准：dialServerKeepalive（小写 a），单位秒。
			fmt.Fprintf(&b, "transport.dialServerKeepalive = %d\n", frpcKeepaliveSeconds)
		}
	}
	// 压缩是 per-proxy 的，放在下面的 [[proxies]] 里（见下）。
	for _, t := range cfg.Tunnels {
		// tcp 与 http 两种都要生成；udp 等未知类型必须跳过 —— frpc 解析不了会直接
		// 退出，一条坏记录就把这台机器上所有隧道一起拖下线。
		svc := strings.ToLower(strings.TrimSpace(t.Protocol))
		if svc == "" {
			svc = "tcp"
		}
		if svc != "tcp" && svc != "http" {
			continue
		}
		host, port := splitHostPort(t.LocalAddr)
		// transport.useCompression：跨境 / 小带宽链路上唯一的软件侧增益。
		//
		// 实测背景（2026-10-28）：服务器在东京，跨境链路上 frp 的协议开销占比很高，
		// 对 HTTP 响应体（HTML/JS/CSS/JSON）做一次压缩通常能换回 3~5 倍有效吞吐。
		// 对已压缩内容（jpeg/zip/tls）没有收益，但只多花 CPU —— 现代 CPU 的 deflate
		// 在几百 MB/s 量级，而这条链路上限只有几十 KB/s，代价可忽略。
		//
		// 开关由面板下发（设置 → 隧道传输）；nil = 老面板没下发，按历史默认开启。
		compress := true
		if cfg.Compression != nil {
			compress = *cfg.Compression
		}
		if svc == "http" {
			// http 不能带 remotePort：frpc 解析失败会直接退出，把整机隧道拖下线。
			fmt.Fprintf(&b, "\n[[proxies]]\nname = %q\ntype = %q\nlocalIP = %q\nlocalPort = %d\ncustomDomains = [%q]\n",
				fmt.Sprintf("t%d", t.ID), "http", host, port, t.Domain)
		} else {
			fmt.Fprintf(&b, "\n[[proxies]]\nname = %q\ntype = %q\nlocalIP = %q\nlocalPort = %d\nremotePort = %d\n",
				fmt.Sprintf("t%d", t.ID), "tcp", host, port, t.PublicPort)
		}
		if compress {
			b.WriteString("transport.useCompression = true\n")
		}
	}
	out := filepath.Join(m.cfgDir, "frpc.toml")
	content := []byte(b.String())
	if err := os.WriteFile(out, content, 0o644); err != nil {
		return "", "", err
	}
	sum := sha256.Sum256(content)
	hash := fmt.Sprintf("%x", sum)
	return out, hash, nil
}

// Reconcile 依据最新配置保活 frpc：配置变化时重启。
// Reconcile 让 frpc 与期望配置保持一致：配置变了重启，进程死了重启。
//
// force=true 时即使配置哈希没变也强制重启 —— 用于「面板上的 frps 从停止
// 变为运行」这种配置不变、但必须立刻抢连的场景。frpc 自己的重连退避是
// 指数增长的（停越久等越久），强制重启能把它按回 1 秒内。
func (m *FrpcManager) Reconcile(cfg shared.AgentConfig, force bool) error {
	// 一条隧道都没有时，frpc 没有任何用处（它存在的唯一目的就是跑 proxies）。
	//
	// 这里必须提前返回，不能让流程顺路走到 EnsureBinary：刚装好还没建隧道的
	// 客户端、或隧道被全部删掉之后，agent 会每 15 秒去 GitHub 拉一份 6MB 的
	// frpc，国内基本必然失败，然后同一条报错刷满日志 —— 真正有用的信息
	// （面板连不上、隧道起不来）会被彻底淹掉。实测就是这个现象。
	//
	// 同时要把已经在跑的 frpc 停掉：隧道删了还连着，对 frps 是脏连接。
	if len(cfg.Tunnels) == 0 {
		m.Stop()
		return nil
	}

	version := cfg.FRPVersion
	if version == "" {
		version = "latest"
	}
	// 源列表随配置一起下发：面板改设置后，客户端下一轮配置就生效，
	// 不需要重装。放在这里而不是 EnsureBinary 里，是为了让"配置"只有一个入口。
	m.SetSources(shared.SourceListFromTokens(cfg.Sources), cfg.SourceMode)
	bin, err := m.EnsureBinary(version)
	if err != nil {
		return fmt.Errorf("frpc 二进制拉取失败: %w", err)
	}
	cfgPath, hash, err := m.GenerateConfig(cfg)
	if err != nil {
		return err
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if !force && m.running && m.hash == hash {
		return nil // 配置未变且进程存活
	}
	// 需要（重新）启动
	if m.cmd != nil {
		_ = m.cmd.Process.Kill()
		time.Sleep(300 * time.Millisecond)
	}
	cmd := exec.Command(bin, "--config", cfgPath)
	// frpc 的报错必须进 agent 日志：它退出时 agent 只看得到"进程没了"，
	// 而"为什么"全在这一行里（端口被占、token 不匹配、localPort 非法…）。
	out := newLineLogger("frpc")
	cmd.Stdout = out
	cmd.Stderr = out
	if err := cmd.Start(); err != nil {
		return fmt.Errorf("启动 frpc 失败: %w", err)
	}
	// 把 frpc 交给作业对象托管：agent 被强杀时它不会变成孤儿。
	// 失败只记一行 —— 退回到老行为，不能因此让隧道起不来。
	if err := adoptProcess(cmd.Process); err != nil {
		log.Printf("[agent] frpc 未能纳入作业对象托管（agent 异常退出时可能留下孤儿进程）: %v", err)
	}
	// PID 落盘：Linux 上没有 Job Object，靠这条记录在下次启动时收掉孤儿。
	m.writePID(cmd.Process.Pid)
	m.cmd = cmd
	m.hash = hash
	m.running = true
	m.applied = transportSummary(cfg)
	// 回调必须认领自己的进程：配置变更时 Reconcile 会先 Kill 旧进程再起新进程，
	// 旧进程的 Wait 稍后才返回。如果不判断 m.cmd 是否还是自己，旧回调会把
	// 新进程的 running 误置为 false —— 于是下一轮 Reconcile 又重启一次 frpc，
	// 变成每 15s 无谓重启一次隧道。
	go func(c *exec.Cmd, w *lineLogger) {
		err := c.Wait()
		// 先把缓冲里那半行（通常就是报错本身）落盘，再判状态。
		w.Flush()
		m.mu.Lock()
		self := m.cmd == c
		if self {
			m.running = false
			m.cmd = nil
		}
		m.mu.Unlock()
		// 只记"意外退出"：配置变更时是我们自己 Kill 的，那种退出没有意义。
		// 意外退出必须留一行，否则现场只剩「隧道全掉了」这一个结论。
		if self && err != nil {
			log.Printf("[agent] frpc 已退出（不由配置变更触发）：%v；原因见上方 [frpc] 行", err)
		}
	}(cmd, out)
	return nil
}

func (m *FrpcManager) Stop() {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.cmd != nil {
		_ = m.cmd.Process.Kill()
		m.cmd = nil
	}
	// running / hash 必须一起清掉：Reconcile 靠它们判断"配置没变就别重启"，
	// 停掉后若还留着 running=true，后续同配置回来时会被误判成"还在跑"，
	// 于是隧道明明该起却一直不起。
	m.running = false
	m.hash = ""
	m.clearPID()
}

func hostOf(addr string) string {
	i := strings.LastIndex(addr, ":")
	if i < 0 {
		return addr
	}
	return addr[:i]
}

func portOf(addr string) int {
	i := strings.LastIndex(addr, ":")
	if i < 0 {
		return 0
	}
	p := 0
	fmt.Sscanf(addr[i+1:], "%d", &p)
	return p
}

func splitHostPort(local string) (string, int) {
	return hostOf(local), portOf(local)
}
