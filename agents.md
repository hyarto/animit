# agents.md — animit (Anime Vinca → QNN / Hexagon V75 NPU)

> 这是 animit 子工程的记忆文件。跨对话工作先读本文件 + todo.md。每完成一步就更新(防止进度丢失)。
> 本文件的权威副本: Mac `~/project/animit/agents.md`;dev 机 `~/qnnproject/work/animit/agents.md` 是同步副本。
> 同步命令 (沙箱): `source ~/.ts-tools/env.sh; rscp put animit/agents.md project/animit/agents.md; rscp put animit/todo.md project/animit/todo.md; ./animit/dev.sh 'cat > ~/qnnproject/work/animit/agents.md' < animit/agents.md` (todo 同理)
> 另有 dev 机上更早的 DLSS→V75 项目记录: `~/qnnproject/agents.md` (QAIRT 环境、真机部署、踩坑,必读)。

## 任务
把 anime 版 Oleander 设计的学生模型 (HF bucket `heyanzhuo/samples/train-anime-vinca/{cfg6,cfg12}/ema.pt`, 183.7M 参数,
18x12 与 9x6 两个分辨率都有 DiT 块, 条件生成, 不带 pose) 转成 QNN (Hexagon V75 / SD8Gen3 NPU), 先做单个 (不做 batch),
真机测速。只看 latent, 要看图用 TAEF2 (原版 madebyollin/taef2 → `legit-taef2-base-decoder`)。
最终产物放到 GitHub prerelease `hyarto/Legit-DiT-LiteRT` tag `v0.1.0-pre` (作为 anime 模式的另一个模型选择)。

## 机器 / 访问 (凭据不写进仓库; 沙箱里在 ~/.ts-tools/env, 权限 600)
- 沙箱 (本对话的操作端): 每次新对话沙箱都是新的 (工作目录 `/home/user/sandbox`, 本工程目录 `animit/`), 要重新连:
  `cd animit && bash setup.sh --ts-key <key> --host 100.84.142.81 --user reolink --pass '<pw>' --gh-token <ghp> --xfer`
  (setup.sh 来自 https://github.com/hyarto/ts-tools/releases/latest/download/setup.sh)。完成后 `source ~/.ts-tools/env.sh` 得到 rssh/rscp/xfer/xfer-up。
  本次(第二次)沙箱是 TUN 模式 (TS_USERSPACE=0), 不再需要 userspace ProxyCommand。
- Mac: reolink@100.84.142.81, 项目目录 ~/project。`rssh '<cmd>'` (默认 shell 是 zsh)。
- dev linux (x86_64, Ubuntu24.04, 16C/46G, RTX5060 8G): 主机名 app, `dev@100.104.234.78:2201`。无 sudo。
  **沙箱直连 dev:2201 超时** (tailscale 走 DERP, TCP 不通), Mac 到 dev 是通的 → 用 `animit/dev.sh '<cmd>'`
  (经 Mac 的 `nc` 做 ProxyCommand, 见脚本; 注意 Mac 不允许 ssh -L 端口转发, 所以必须用 ProxyCommand+nc)。
  `dev.sh` 内容在沙箱 animit/ 下, 丢了就按上面描述重写 (outer: sshpass -p <dev pw> ssh -p 2201 ... -o ProxyCommand="sshpass -e ssh reolink@mac nc %h %p")。
  QAIRT 2.53 在 dev `~/qnnproject/qairt/2.53.40.261203`。
- 真机 SD8Gen3: root@192.168.124.9 (只能从 dev/Mac 访问), 经 dev 的 `~/qnnproject/work/bin/phone "<cmd>"` / `phonescp` / `phoneget`。systemd glibc aarch64 Linux, 不是 Android。
- 后台任务必须 `setsid nohup ... </dev/null >log 2>&1 &`。**不要在命令里写 `pkill -f "<和自己命令行相同的串>"`**(会杀掉自己的 shell)。

## 目录 (dev: `~/qnnproject/work/animit/`)
- `src/{cfg6,cfg12}/ema.pt` 已下载; `src/cfg6.safetensors` 已转; `litert/` = Legit-DiT-LiteRT 克隆 (legit_litert/{dit,ops,anime}.py)
- `venv/` (torch/onnx 导出), `qenv/` (qairt-converter 用的 python), `env.sh` (QAIRT 环境, `. env.sh`)
- `export_onnx.py <cfgN> [--host-cond] [--taps] [--tag]` → `out/cfgN/dit[_hc][_taps].onnx`, `ref/*.npy` (fp32 参考轨迹+tap), `io.json`, `cond.bin`
- `pipeline.sh <cfgN> <onnx> <tag>`: ONNX→DLC(fp16, preserve_io_datatype)→V75 context binary (`compile.sh`, cfg/htp_v75_<tag>.json: vtcm 8MB, O=3, soc_id 57)→部署到真机 `/data/animit/<cfgN>/`
- `runner/dit_run.cpp` (用 `runner/build.sh` 以 zig 交叉编译为 aarch64, 真机 `/data/animit/dit_run`): 模式 info/exec/bench/sample; `phone_exec.sh <mode> <ctx> ...` 在真机上调用它
- `mkraw.py` 写 raw 输入; `compare.py` 比较 NPU 6 步轨迹 vs fp32 参考; `taps_cmp.py <out/cfgN> <taps输出目录>` 逐层对比; `diag_norm.py` output_norm 诊断
- 真机: `/data/dlss_v75/{bin,lib}` (QNN 运行库, 旧 DLSS 项目留下), `/data/animit/{lib2,cfg6,dit_run}`

## 已知背景
- tflite 版 `legit-dit-anime-vinca-cfg6/12.tflite` 已在 prerelease 里 (729MB, fp32)。manifest: models.anime-vinca。
- fp16 激活峰值: cfg6 52.3 / cfg12 44.8 (无 massive activation), 但 bottleneck/dec 块残差流到 ~190 (token_norm 用 `_SQ_SCALE`=1/16 预缩放避免 d*d 溢出) => QNN FP16 可行。
- DiT 接口 (原): x (1,36,24,32 NHWC latent) time_feat/step_feat (1,256) global_onehot local_onehot; anime 不用 pose。
  ONNX/QNN 用 NCHW: x[1,32,36,24] (潜变量 36x24, 通道32)。CFG 已烘焙进权重, 每步一次前向 `x ← x − dt·v`。cfg6=6 步, cfg12=12 步。
  schedule: shift=3 的 flow schedule, sched[i]=shift*u/(1+(shift-1)u), u=1-i/steps。time_features(v)= cos/sin(v*1000*10000^(-i/128))。
- **host-cond**: cond = silu(time_mlp(tf(t)) + step_mlp(tf(dt)) + global_proj(global_onehot)) 是一个640维向量。它是大数相消的 MLP, fp16 在 NPU 上算误差 ~4% 且污染每个块 → 放主机 fp32 算 (cond.bin 存权重, 布局见 export_onnx.write_cond_bin), NPU 图输入变成 x[1,32,36,24], cond[1,640], local_onehot[1,15,85]。

## 进度日志 (新的在下面追加)
- 2026-12-16 #1: 打通 tailscale → Mac/dev; 发现 dev 上已有 DLSS→V75 的全套 QAIRT 流程; 找到 prerelease 在 Legit-DiT-LiteRT。
- 2026-12-16 #1(未记录, #2 从 dev 文件时间戳+结果文件还原): cfg6 ONNX 导出→DLC→V75 context→真机运行均已打通。
  * 纯 fp16 全图 (dit_fp16, in-graph cond): step0 v relL2 6.7%, 6 步终 latent relL2 15.2%, corr 0.988 (npu_vs_fp32.json)。
  * 逐层 taps 比较 (taps_cmp.py): 误差从 t_eh0 就有 3% → 根因是 cond MLP 在 fp16 (见 host-cond)。改 host-cond (`dit_hc_taps`) 后:
    所有块 relL2 0.1–0.4% (t_bn7 0.44%, t_dm1 0.34%), 速度场 4.3%, **全部剩余误差来自 t_onorm (output_norm) 5.1%**。
  * `diag_norm.py` 结论: NPU 的 output_norm 输出 ≈ `LN(x)*weight` **没有加 bias** (与 no-bias 的 relL2 3.3e-4, 与带 bias 5e-2); bias |b|≤0.186。即 QNN/HTP 丢了 LayerNorm 后的 Add(bias)。
- 2026-12-16 #2: 计划修复: 导出时把 output_norm 的 bias 从图里去掉, `conv0(b_map)` (无 conv bias, 含 zero-padding 边界) 预算成 fp32 常量 `vbias.bin` [1,32,36,24], 主机加到速度场。再把 runner 的 sample 模式改成 host-cond + vbias。
- 2026-12-16 #2 **cfg6 修复并验证成功** (tools/export_onnx.py `--host-cond --onorm-fold`, runner `sample --cond-bin --vbias`):
  * output_norm 的 weight 折进 output conv, bias 贡献 conv0(b-map) 预算成 vbias.bin 由主机加; 折叠后图+vbias 与原模型差 1.7e-5。
  * 真机 NPU (V75, burst) 6 步采样 vs fp32: 速度场 relL2 0.28%–0.74%, **终 latent relL2 0.51%, corr 0.99999** (npu6hc, 原来 15.2%)。
  * **速度: NPU 14.6 ms/步, cfg6 6 步 sample 中位数 88.0 ms (min 86.7, max 90.1; 含主机 fp32 cond MLP + 减法)**。context 加载 141 ms, 349 MiB。
  * 产物: dev `out/cfg6/qnn/ctx/dit_hc_of_v75.bin` (366MB, V75 context), `out/cfg6/{cond.bin,vbias.bin}`; 真机 `/data/animit/cfg6/{dit_hc_of_v75.bin,data/*}`。
  * 真机内核其实是 android14 (pineapple) aarch64; 退出时的 `<E> exits ... m_mutex` 是旧运行时的无害噪声。
  * 工具备份在沙箱 animit/tools/ (export_onnx.py, dit_run.cpp, pipeline.sh, ...) —— 这是 dev 上文件的副本, 发布时要放进仓库。
  * cfg12: 后台跑 `export_onnx cfg12 --host-cond --onorm-fold && pipeline.sh` → dev `pipe12.log`。
- 2026-12-16 #2 **cfg12 同样成功**: `export_onnx.py cfg12 --host-cond --onorm-fold && pipeline.sh cfg12 dit_hc_of.onnx dit_hc_of` (dev out/cfg12/…, 真机 /data/animit/cfg12/)。
  真机 12 步采样 vs fp32: v relL2 0.27%–0.89%, **终 latent relL2 0.58%, corr 0.99999**; **15.0 ms/步, 12 步 median 180.3 ms (min 175.0, max 183.9)**。
  真机脚本: `/data/animit/phone_sample.sh <cfgN> <steps> <outdir> [n] [perf] [--dump]` (源: tools/phone_sample.sh)。
- 2026-12-16 #2 **TAEF2 目视验证**: 原版 TAEF2 decoder (release 里 legit-taef2-base-decoder.tflite, dev 上 `decode_taef2.py` + ai-edge-litert) 解码 NPU latent vs fp32: PSNR cfg6 54.07 dB / cfg12 53.45 dB (未修复的旧版 27.29 dB, 肉眼可见偏暗/细节糊)。
- 2026-12-16 #2 **perf 模式 (cfg6 6 步 median)**: off 103.4 ms / burst 91.7 ms (另一次 88.0) / turbo 90.0 ms。burst 与 turbo 差别很小。
- 2026-12-16 #2 **已发布到 prerelease hyarto/Legit-DiT-LiteRT v0.1.0-pre** (tools/publish_qnn.py, 只新增资产, 旧 29 个 tflite 未动):
  `legit-dit-anime-vinca-{cfg6,cfg12}.v75.{ctx,cond,vbias}.bin`, `qnn-v75-tools.tar.gz`, `qnn_preview_cfg{6,12}.png`, `qnn_report_anime-vinca.json`;
  manifest.json 仅在 `models.anime-vinca.qnn` 下新增条目 (已逐项核对其余内容与旧版一致; 旧版备份: 沙箱 animit/manifest.orig.json, dev manifest.json.bak-*)。
  注意 ctx.bin 绑定 V75 + QAIRT 2.53 (运行库用真机 /data/dlss_v75/lib), 不可移植到其它 SoC/SDK。
## 剩余可选项
- Android 真机 (非这块 systemd 板) 上验证; TAEF2 也上 NPU; 多 prompt 的质量验证 (目前只测了 1 组随机 condition 的轨迹);
- INT8/W8A16 量化 (现在 FP16 已 88/180ms, 暂无必要); batch 版 (用户说先不做); mask 版 (还没训好)。

---
# ===== 第 3 次对话 (#3): Android 应用 =====
目标: 用 cfg6/cfg12 的 QNN V75 ctx + LiteRT TAEF2 解码器, 做无限 feed 的 Android 应用, 发布到 GitHub 公开仓库 `hyarto/animit`。
## 沙箱 (本次 #3) 状态
- 工作目录 `/home/user/sandbox/animit` (本工程), setup.sh 已跑通 (userspace/TUN 见 ~/.ts-tools/env.sh); `dev.sh` 是 dev.sh.txt 改名。
- Android 工具链 (极简, 无 gradle): `install_android.sh` => ~/android-sdk (cmdline-tools, platform-34, build-tools 34.0.0, NDK 27.0.12077973) + JDK17 (apt)。
- QNN 头文件/Android 库从 dev 取: `qnn/include/QNN`, `qnn/lib/aarch64-android/{libQnnHtp,libQnnHtpV75Stub,libQnnSystem}.so`, `qnn/lib/hexagon-v75/unsigned/libQnnHtpV75Skel.so` (这些是高通 SDK 文件, 不进 git, 用 `tools/fetch_qnn_libs.sh` 取)。
- LiteRT: Maven `com.google.ai.edge.litert:litert:1.4.1` + `litert-api:1.4.1` 的 AAR (放 deps/, 不进 git, `tools/fetch_deps.sh`)。
- python venv `~/venv` (ai-edge-litert numpy pillow) 用来在沙箱里解码 latent。
## 应用结构 (app/)
- `jni/animit_core.{h,cpp}`: QNN 采样核心 (来自 dit_run.cpp, 无 Android 依赖); `animit_jni.cpp` JNI; `animit_cli.cpp` = 真机(systemd glibc)上的同核测试 CLI。
- Java (无 AndroidX, 无 Kotlin): `src/com/hyarto/animit/*.java`; `build_apk.sh` 手工流水线 (aapt2 → javac → d8 → zip → zipalign → apksigner)。
- 模型文件: App 首次运行从 GitHub prerelease 下载 (ctx 366MB + cond + vbias) 到 getExternalFilesDir/models, 也可 adb push 到同目录。TAEF2 解码器 tflite (5.7MB) 与词表 attributes-anime.json 打包在 assets。
## 已验证 (#3)
- animit_core 用 zig 交叉编译成 CLI, 在 8Gen3 真机上 cfg6 跑通: 6 步 ~88 ms (npu ~80 + host cond ~5)。**只用 libQnnHtp/Stub/Skel/System 四个库, 不需要 libQnnHtpPrepare (91MB)**。
- 解码输出 [1,288,192,3] (H=288,W=192, 竖图), TAEF2 解码 latent NHWC [1,36,24,32]。四个种子+同一条件的图一致、质量正常 (t/c6.png)。
- 条件编码: Schema 字段按字母序, 值从 1 编号, 0=未设置; global_onehot [3,145] (anime_outfit, anime_style, domain), local_onehot [15,85]。
## 注意
- 没有真 Android 设备可测 APK (真机板是 systemd glibc Linux)。APK 只做了构建 + aapt 校验, 在真 Android 上运行需用户反馈。
## 发布 (#3)
- 仓库 https://github.com/hyarto/animit (public), release v0.1.0 (prerelease) 含 `animit-v0.1.0.apk` (13.6MB, debug 签名, arm64-v8a)。
- 发新版: `app/build_apk.sh` → `curl` 上传到 release (见 git log / 上面命令); 推送用 `git -c http.extraheader="Authorization: basic $(printf 'x-access-token:%s' $GH|base64 -w0)" push https://github.com/hyarto/animit.git main` (token 不写进 remote)。
- dev.sh 需要环境变量 `DEV_PASS` (dev 机密码, 不入库)。
- 真机板上的测试产物: `/data/animit/animit_cli`, `/data/animit/libmin/` (4 个库), 输出 `/data/animit/t1/*.nhwc`。
## 下一步想法
- 真 Android 机验证 (若失败看 `adb logcat -s animit`: 先查 dlopen / FastRPC / skel 路径 / 签名 PD)。
- 非 V75 SoC: 需要对应 SoC 的 ctx 重新编译; 或做 tflite(GPU) 回退 (729MB fp32, 很慢)。
- 可加: 同条件多种子"变体"、锁定属性 UI、cfg12 时 VAE 流水线并行 (NPU 生成与 CPU 解码重叠)。

---
# ===== 第 4 次对话 (#4): VAE 上 NPU + UI 升级 + 镜像测速 + 喜好学习 =====
## 沙箱 (#4)
- 沙箱 ~/sandbox 是 e2b 容器, sudo 可用; setup.sh 在 /tmp/setup.sh (重新下载即可); 仓库克隆在 ~/sandbox/animit; dev.sh 现在需要 `export DEV_PASS=<dev 密码>`。
- install_android.sh 已修 (缺 mkdir -p $ANDROID_HOME)。
## VAE (TAEF2 decoder) -> QNN V75 (已完成)
- `tools/export_vae.py <taef2.safetensors> <out> --latent final.raw`: 用 legit_litert.taef2 (base 变体, 折叠 clamp*3 与 2y-1) 导出 NCHW ONNX: lat[1,32,36,24] -> rgb[1,3,288,192] (~[-1,1])。
- 权重: https://huggingface.co/madebyollin/taef2/resolve/main/taef2.safetensors (10.7MB, dev 可直连 HF)。
- dev: `pipeline.sh vae vae.onnx vae` (fp16, 15.0 GMAC, 1.7M 参数) -> `out/vae/qnn/ctx/vae_v75.bin` (3.2MB, 编译 0.4s); 真机 `/data/animit/vae/`。
- **真机结果: NPU 3.2 ms (bench median 3.16), 对 fp32 torch 参考 PSNR(8bit) 60.3 dB, 最大差 2 级, relL2 0.18%**。之前 LiteRT CPU(4线程) 解码要慢得多 (应用里显示的 VAE ms)。
- graph 输入名 `lat`, 输出名 `rgb` (fp32 io)。
- **应用集成 (#4, 已编译, 真机板 CLI 已验证)**: `animit_core` 的 Engine 现在有两个 `Model` (dit / vae), 共用 backend+device。`loadVae(ctx)` / `decodeLast(argb*, ms*)` (JNI: `Native.loadVae/decodeLast`), `generate()` 把最终 NCHW latent 存进 `lastLat`, 解码结果是 packed ARGB int[288*192]。
  VAE ctx 打包进 APK assets (`app/assets/taef2_v75.ctx.bin`, 3.2MB, 首次运行拷到 filesDir); 若 NPU 加载失败自动回退到旧的 LiteRT CPU 解码 (`Decoder.java`, assets/taef2_decoder.tflite)。
  真机板 CLI (`animit_cli --vae vae_v75.bin`): cfg6 单张 DiT ~90 ms + VAE 3.3 ms, 图正常 (目视)。CLI 编译: dev 上 `~/qnnproject/work/venv/bin/python -m ziglang` (build_cli_phone.sh 用 `ZIGPY=` 指定)。
## UI / 功能 (#4, v0.2.0)
- 版面 x1/x2/x3: 顶栏按钮循环切换 / 双指缩放 / 设置里分段按钮; ListView 每行 N 个 Cell (无 AndroidX/RecyclerView), 生成中的位置显示脉动骨架。
- 点赞: 心形按钮或双击图片; 单击打开全屏查看器 (Like/Save/Close)。**喜好学习** (`Taste.java`): 每次 like 给该图的每个属性值 +1 (旧分数衰减 3%), 之后每字段按 exp(0.9*score) 采样, 25% 纯探索; 可选局部字段是否出现按"被赞图里出现的频率"调整; 持久化在 SharedPreferences("taste"), 设置里有开关和"Clear learned preferences", 并显示 Favourites。
- 下载镜像 (`Mirrors.java`): gh-proxy 系前缀列表 + direct; 测速 = 对真实模型文件 Range 取前 384KB, 记录 KB/s (失败=0, 之后跳过); 模式 auto(最快, 失败自动换下一个) / direct / 指定; 首次下载若没测过会先自动测速。设置里 "Test speed"。沙箱(海外)实测: gh-proxy.com / gh-proxy.org 可用, ghproxy.net 很慢, 其余多数连不上 (国内网络结果会不同, 所以 App 里实测)。
- **签名**: 本沙箱新生成了 debug keystore (~/.animit-debug.keystore), 与 v0.1.0 的不同 => 装过 v0.1.0 的需先卸载。keystore 已备份到 dev `~/qnnproject/work/animit/app_backup/animit-debug.keystore` (Mac 离线时备份在 dev; 不入库), 以后构建请取回同一把。
- 没有真 Android 设备/模拟器可跑 UI, UI 只做过编译 + apksigner 校验; 请用户反馈 (先看 `adb logcat -s animit AndroidRuntime`)。

---
# ===== 第 5 次对话 (#5): v2.1.0 — 修复加载闪烁 + 大量动画 + 新 UI, keystore 入库 =====
## 沙箱 (#5)
- 工作目录 `/home/user/sandbox/animit` (= 本仓库克隆, 文件工具的根是 `~/sandbox`, 路径写 `animit/...`)。沙箱 1GB 内存/2 核, 无 KVM => 不能跑模拟器, UI 只能编译验证。
- 重连: `bash setup.sh --ts-key <key> --host 100.84.142.81 --user reolink --pass '<pw>' --gh-token <ghp> --xfer --no-docs` (setup.sh 见上)。dev 直连通 (5s), 也可用 `DEV_PASS=<pw> ./dev.sh '<cmd>'`。
  **注意 dev.sh 里远程命令用单引号, 否则 `~`/`$HOME` 会被沙箱本地展开。**
- 工具链: `bash install_android.sh` (~2 分钟), `tools/fetch_deps.sh` (LiteRT AAR), QNN 库用 `cd dev:~/qnnproject/qairt/2.53.40.261203 && tar cf - include lib/aarch64-android/{libQnnHtp,libQnnHtpV75Stub,libQnnSystem}.so lib/hexagon-v75/unsigned/libQnnHtpV75Skel.so | tar xf - -C qnn` 取 (不入库)。
- 构建: `app/build_native.sh` (已有 build/jniLibs 则 build_apk.sh 会跳过; `REBUILD_NATIVE=1` 强制) → `app/build_apk.sh` → `app/build/animit.apk`。
## keystore (按用户要求入库, 没关系)
- `keystore/animit-debug.keystore` (PKCS12, alias `animit`) + `keystore/keystore.properties` (storePassword=keyPassword=`android`)。证书 SHA-256 `37:35:88:FE:CC:5A:63:EA:19:C3:67:AC:A0:8D:E9:0F:7F:79:19:EC:15:DD:FD:34:70:49:54:E3:C2:08:49:55`。
  与 v0.2.0 同一把 (dev `~/qnnproject/work/animit/app_backup/` 的备份), 所以 v0.2.0 → v2.1.0 可直接覆盖安装; v0.1.0 (另一把 key) 需先卸载。
- `build_apk.sh` 现在默认用仓库里的 keystore (`KEYSTORE=`/`KEYSTORE_PASS=` 可覆盖); .gitignore 已去掉 `*.keystore`。
- 备份: dev `~/qnnproject/work/animit/app_backup/` (原有), Mac `~/project/animit/app_backup/` (#5 补上)。
## 闪烁 bug 根因 (0.2.0) 与修复
- 根因: 每来一张图/点一次赞都 `notifyDataSetChanged()` → 所有可见 Cell 重新 `bind`。旧 Cell 的状态 (`skeleton` 标志 + 挂在 `frame` 上的 alpha ObjectAnimator + 复用的 convertView) 与 index 无关,
  ListView 回收/换位后: 骨架的 pulse 动画被重启/取消 (alpha 回跳), 已加载的 Cell 被当成"刚从骨架变成图"而重放 0→1 渐显, 且每次 bind 都 `setImageBitmap`/`setAlpha` => 整屏同时闪。 骨架 alpha 动画 phase 也全部一致 => "一起闪"。
- 修复 (`MainActivity.Cell`): bind **幂等** (`boundKey==item` 时只同步爱心, 什么都不动); 渐显只在"这个格子正显示着第 N 个骨架、现在收到第 N 张图"时播放; 骨架改成 `Shimmer` Drawable (纯时钟函数, 无 per-view 动画状态, 带 per-index 相位形成流动波浪);
  图渐显只动 `img` 的 alpha/scale (frame 裁剪), 淡入期间 Shimmer 垫在下面, 动画结束才移除; 被回收出内存的旧图改成线程池异步解码 (不再在 getView 里同步 decodeFile)。
## v2.1.0 新增动画 / UI
- 标题渐变流光 (ValueAnimator + LinearGradient matrix), 头部分层入场; 全部按钮 `pressable` (按下缩放+回弹) + RippleDrawable; 主按钮渐变粉→紫。
- 状态栏 `PulseDot` (琥珀=加载 / 绿=就绪 / 红=错误, 带光晕)。 设置页: 上滑淡入 + 卡片依次入场, 关闭下滑淡出。 查看器: 弹性放大入场, 上下拖动/关闭按钮/返回键退出 (拖动时缩放+背景变淡)。
- 双击/点♥: 大爱心 + 8 个小爱心/星星散开, ♥ 弹性放大。 切换 x1/x2/x3: 列表缩放淡入。 下载页: `OrbView` (漂浮色球+旋转环+呼吸 ✦) + `GradientBar` (缓动进度+流光, 测速时不定进度); 页面淡入淡出。
- 新图标 (渐变底 + 星)。 版本 2.1.0 (versionCode 21)。
- 新增文件: `Shimmer.java OrbView.java GradientBar.java PulseDot.java`。
## 验证状态
- 只验证了编译/apksigner/aapt; 没有真 Android 设备 (沙箱无模拟器)。请用户反馈, 先看 `adb logcat -s animit AndroidRuntime`。
