package panel

import (
	"fmt"
	"html"
	"io"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	qrcode "github.com/skip2/go-qrcode"
)

// releaseRepo 是发布资产的来源仓库。整个项目的 CI / 发布地址都绑定在这里，
// 换仓库只需要改这一行。
const releaseRepo = "1370339317/frpeasy"

// androidApkURL 按面板自身版本拼出 APK 的下载地址。
//
// 用版本号而不是 releases/latest：latest 只对固定文件名有效，而 APK 名里带版本，
// 拼版本号反而更确定——面板是哪个版本，就下发那个版本的客户端，不会错配。
func (p *Panel) androidApkURL() string {
	v := strings.TrimPrefix(p.version, "v")
	return fmt.Sprintf("https://github.com/%s/releases/download/v%s/frpeasy-agent-android-%s.apk", releaseRepo, v, v)
}

// androidDeepLink 生成预填参数的深链。
//
// 为什么不做"每个面板二次打包 APK"：那样每个面板都要维护一份签过名的产物，
// 版本一升就要重打包，分发和校验都会失控。深链把参数放在链接里，一份 APK
// 通吃所有面板，而且参数改起来不用重新签名。
func (p *Panel) androidDeepLink(r *http.Request) string {
	tok := p.db.GetSetting("install_token")
	return fmt.Sprintf("frpeasy://setup?server=%s&token=%s",
		url.QueryEscape(p.resolvePanelBase(r)), url.QueryEscape(tok))
}

// androidSetupURL 给用户/二维码用的入口：一个链接同时负责下载与预填。
func (p *Panel) androidSetupURL(r *http.Request) string {
	return p.resolvePanelBase(r) + "/android/setup"
}

// apkMu 保证并发请求只触发一次下载。
var apkMu sync.Mutex

// androidApkHandler GET /android/apk
//
// 面板**自己**把 APK 拉下来并缓存到 <data>/bin，再本地发给浏览器。
//
// 为什么不再 302 到 GitHub：用户的网络到不了 GitHub（实测连接被重置），
// 点下载会直接失败；而服务器到 GitHub 是通的。让服务器代取一次、缓存下来，
// 之后所有客户端都从面板直连下载，不再依赖外网的可达性。
func (p *Panel) androidApkHandler(w http.ResponseWriter, r *http.Request) {
	v := strings.TrimPrefix(p.version, "v")
	name := fmt.Sprintf("frpeasy-agent-android-%s.apk", v)
	dst := filepath.Join(p.dataDir, "bin", name)

	if _, err := os.Stat(dst); err != nil {
		if ferr := p.fetchAPK(dst, p.androidApkURL()); ferr != nil {
			http.Error(w, "面板缓存 APK 失败："+ferr.Error()+
				"。可稍后在服务器上手动把 APK 放到 "+filepath.Dir(dst)+" 再试。",
				http.StatusBadGateway)
			return
		}
	}
	w.Header().Set("Content-Type", "application/vnd.android.package-archive")
	w.Header().Set("Content-Disposition", `attachment; filename="`+name+`"`)
	w.Header().Set("Content-Length", fmt.Sprint(fileSize(dst)))
	// 禁止浏览器缓存旧包：/android/apk 的 URL 永远不变，不加这个头的话手机会
	// 直接拿本地缓存（旧版本）而不去问服务器，装了还是老的。
	w.Header().Set("Cache-Control", "no-store, no-cache, must-revalidate")
	w.Header().Set("Pragma", "no-cache")
	http.ServeFile(w, r, dst)
}

// fetchAPK 从 release 下载到本地缓存；先写 .part 再 rename，避免半截文件被当成有效产物。
func (p *Panel) fetchAPK(dst, src string) error {
	apkMu.Lock()
	defer apkMu.Unlock()
	if _, err := os.Stat(dst); err == nil {
		return nil // 等待期间别的请求已经下好了
	}
	if err := os.MkdirAll(filepath.Dir(dst), 0o755); err != nil {
		return err
	}
	client := &http.Client{Timeout: 240 * time.Second}
	resp, err := client.Get(src)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("下载返回 %d", resp.StatusCode)
	}
	tmp := dst + ".part"
	f, err := os.Create(tmp)
	if err != nil {
		return err
	}
	n, cerr := io.Copy(f, resp.Body)
	f.Close()
	if cerr != nil {
		_ = os.Remove(tmp)
		return cerr
	}
	// 低于 1MB 基本可以确定是错误页而不是 APK
	if n < 1<<20 {
		_ = os.Remove(tmp)
		return fmt.Errorf("下载内容只有 %d 字节，疑似错误页", n)
	}
	return os.Rename(tmp, dst)
}

func fileSize(path string) int64 {
	if st, err := os.Stat(path); err == nil {
		return st.Size()
	}
	return 0
}

// androidQRHandler GET /android/qr?u=/android/apk
//
// 生成二维码图片（PNG）。u 只接受站内相对路径（/ 开头），其内容展开为
// resolvePanelBase(r)+u —— 这样二维码里带的是用户当前访问的那个公网地址，
// 不会因为服务器自己不知道对外地址而写成 127.0.0.1。
//
// 手机扫一下就能下载（首页需要「没 WiFi、也不方便发链接」的场景）。
func (p *Panel) androidQRHandler(w http.ResponseWriter, r *http.Request) {
	u := strings.TrimSpace(r.URL.Query().Get("u"))
	if u == "" || !strings.HasPrefix(u, "/") || strings.Contains(u, "://") {
		http.Error(w, "u 必须是以 / 开头的站内路径", http.StatusBadRequest)
		return
	}
	target := p.resolvePanelBase(r) + u
	png, err := qrcode.Encode(target, qrcode.Medium, 512)
	if err != nil {
		http.Error(w, "生成二维码失败："+err.Error(), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "image/png")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(png)
}

// androidSetupHandler GET /android/setup
//
// 手机浏览器打开这一个地址即可：下载 APK + 打开 App 时自动带上面板地址与令牌。
// 面向不想敲命令、也不想手抄令牌的用户。
func (p *Panel) androidSetupHandler(w http.ResponseWriter, r *http.Request) {
	deep := p.androidDeepLink(r)
	// 必须指向面板自己的 /android/apk：面板会缓存并本地下发。
	// 直接给 GitHub 直链在受限网络下等于"点了没反应"。
	apk := "/android/apk"
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	fmt.Fprintf(w, `<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>frpeasy 客户端</title>
<style>
body{font-family:-apple-system,system-ui,sans-serif;margin:0;padding:24px;background:#f7f8fa;color:#1b1f24}
h1{font-size:20px;margin:0 0 8px}
p{font-size:14px;line-height:1.7;color:#4a5260}
a.btn{display:block;text-align:center;background:#0b63f6;color:#fff;text-decoration:none;
padding:14px;border-radius:10px;font-size:16px;margin:20px 0}
code{display:block;word-break:break-all;background:#eef1f5;padding:10px;border-radius:8px;font-size:12px}
small{color:#7a8494}
.qr{display:flex;gap:16px;justify-content:center;margin:8px 0}
.qr img{background:#fff;border:1px solid #dde2ea;border-radius:10px;padding:6px}
</style></head><body>
<h1>frpeasy 端口映射客户端</h1>
<div class="qr">
<img src="/android/qr?u=/android/setup" alt="扫码打开本页" width="150" height="150">
<img src="/android/qr?u=/android/apk" alt="扫码直接下载" width="150" height="150">
</div>
<p style="text-align:center;margin-top:4px" class="small">左：扫码打开安装页　右：扫码直接下载 APK</p>
<p>① 先装 APK；② 再点「打开并自动配置」，面板地址与令牌会自动填好，只需点开始。</p>
<a class="btn" href="%s">① 下载 APK</a>
<a class="btn" href="%s" style="background:#12a150">② 打开并自动配置</a>
<p><small>如果点 ② 没有跳出 App：先确认 APK 已安装（部分浏览器会拦截自定义 scheme 的跳转）；
也可以在复制下面这段文字后回到 App —— 它会自动识别剪贴板并填好。</small></p>
<code>%s</code>
<p><small>面板地址：%s　·　当前版本：v%s</small></p>
<script>
// 页面加载后自动尝试拉起 App（已安装时直接跳过去，省掉一次点击）。
// 浏览器可能因为没有用户手势而拦截，所以上面那个按钮必须保留。
setTimeout(function () {
  try { window.location.href = %s; } catch (e) {}
}, 600);
</script>
</body></html>`,
		html.EscapeString(apk), html.EscapeString(deep),
		html.EscapeString(deep), html.EscapeString(p.resolvePanelBase(r)),
		html.EscapeString(strings.TrimPrefix(p.version, "v")),
		html.EscapeString(`"`+deep+`"`))
}
