package panel

import (
	"fmt"
	"html"
	"net/http"
	"net/url"
	"strings"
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

// androidApkHandler GET /android/apk —— 跳转到对应的 release 资产。
func (p *Panel) androidApkHandler(w http.ResponseWriter, r *http.Request) {
	http.Redirect(w, r, p.androidApkURL(), http.StatusFound)
}

// androidSetupHandler GET /android/setup
//
// 手机浏览器打开这一个地址即可：下载 APK + 打开 App 时自动带上面板地址与令牌。
// 面向不想敲命令、也不想手抄令牌的用户。
func (p *Panel) androidSetupHandler(w http.ResponseWriter, r *http.Request) {
	deep := p.androidDeepLink(r)
	apk := p.androidApkURL()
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
</style></head><body>
<h1>frpeasy 端口映射客户端</h1>
<p>① 先装 APK；② 再点「打开并自动配置」，面板地址与令牌会自动填好，只需点开始。</p>
<a class="btn" href="%s">① 下载 APK</a>
<a class="btn" href="%s" style="background:#12a150">② 打开并自动配置</a>
<p><small>如果点 ② 没有跳出 App：先确认 APK 已安装（部分浏览器会拦截自定义 scheme 的跳转）；
也可以在复制下面这段文字后回到 App —— 它会自动识别剪贴板并填好。</small></p>
<code>%s</code>
<p><small>面板地址：%s</small></p>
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
		html.EscapeString(`"`+deep+`"`))
}
