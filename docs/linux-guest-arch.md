# Arch Linux ARM 客机：256 GB 虚拟盘 + XFCE 桌面（QEMU 平台）

2026-12-25 真机（小米 14 Pro / Android 17，`dev.pocketvm.debug` 0.11.5）在 PocketVM 的
QEMU 平台上，把 Arch Linux ARM 装进 256 GB 虚拟盘，并用 pacman 装好 **XFCE 4.20** 桌面
（LightDM 图形登录）。这份文档记录「怎么做到的」与踩过的坑。桌面抓帧见
[images/arch-xfce-desktop.jpg](images/arch-xfce-desktop.jpg)。

> 范围说明：Android 侧没有新增代码。客机跑在现有的「Windows / Linux（UEFI）」平台
> （`VmPlatform.UEFI_ARM64`，QEMU TCG）上；AVF（pKVM）是另一条硬件加速路线（见
> [platforms.md](platforms.md) 的「Linux（AVF 加速）」一节），两者无关。
> 第四节的「无 App 的手工调试通道」在 App 界面被锁屏 / 熄屏挡住时，对任何一台 VM 都适用。

## 结果一览

| 项 | 值 |
| --- | --- |
| 客机 | Arch Linux ARM（aarch64），内核 7.4.0-3-aarch64-ARCH |
| 虚拟盘 | `disk.qcow2` 虚拟 256 GB；`/dev/vda2` ext4 **252 G**，可用约 237 G（qcow2 实际占用约 6.2 GB） |
| 分区表 | 保留原 `vda1`（512 MB ESP）；`vda2` 重建为 255.5 G（起始扇区 1050624 与原来一致） |
| 桌面 | XFCE 4.20：`xfce4` `lightdm` `lightdm-gtk-greeter` `xorg-server` `xorg-xinit` `xf86-input-libinput` `mesa` `ttf-dejavu` `noto-fonts-cjk`（pacman 279 包） |
| 登录 | 图形登录 **`alarm` / `alarm`**（Arch Linux ARM 默认账号）；`root` 密码本轮设为 **`root`** |
| 时区 | `Asia/Shanghai`（CST +0800） |
| VM 配置 | 8 vCPU / 8192 MB / TCG（`tcg,thread=multi,tb-size=512`）/ 固件 `QEMU_EFI-2026.11-TPM2-RELEASE.fd` / `virtio-gpu-pci` 显示 / 仅本机 VNC 5900 |
| 备份 | 原 16 GB 盘留在 `vms/<id>/disk16-backup.qcow2`（没删） |

> 凭据提示：`root`/`root` 与 `alarm`/`alarm` 只在这台本地 TCG 虚拟机里有意义，别把这块盘
> 拿去当联网服务用。

## 一、256 GB 盘：扩容根分区（GRUB `init=/bin/bash` → fdisk → resize2fs）

新配的 256 GB qcow2 初始内容来自原 16 GB 盘——分区表还停在 15.5 G（`vda2` 的 ext4 是
4062720 个 4K 块）。根分区挂载着时改不了分区表，所以要从 GRUB 拦下启动、把 init 换成
`/bin/bash`，拿一个 PID 1 的 root shell：

1. QEMU 开机、VNC 画面进 GRUB 菜单（只有一条 `Arch Linux ARM`，`timeout=3`）。用方向键
   （keysym `0xFF54`）连按把倒计时停住（脚本连按了 60 秒）。
2. 按 `e` 进编辑页。原菜单项：

   ```
   setparams 'Arch Linux ARM'

   linux /Image root=UUID=f6a308e5-e652-431e-8960-4a48d0541a99 rw console=ttyAMA0,115200 console=tty0
   initrd /initramfs-linux.img
   ```

   光标初始在第 1 行：下移到 `linux` 行、到行尾，追加 ` init=/bin/bash`，按 Ctrl+X 启动。
3. 起来就是 root shell（`id` → `uid=0(root) gid=0(root)`）。`/etc/profile` 会报
   `[uname -m]: command not found`，是噪音，不影响。
4. 交互式 `fdisk /dev/vda`：`d` → `2` → `n` → 回车（分区号 2）→ 回车（起始扇区 1050624，
   与原分区一致）→ 回车（末尾取默认最大扇区）→ 看到

   ```
   Partition #2 contains a ext4 signature.
   Do you want to remove the signature? [Y]es/[N]o:
   ```

   **必须答 `N`**（不能清 ext4 签名）→ `w` 写盘。`lsblk` 立刻看到 `vda2 255.5G`
   （内核已重读分区表，不用重启）。
5. 在线扩文件系统：`resize2fs /dev/vda2` → 日志
   `resizing filesystem from 4062720 to 66977280 blocks … now 66977280 (4k) blocks long`；
   `df -h /` → `/dev/vda2 252G … 可用 239G`（装完桌面后剩约 237G）。
6. 顺手 `passwd` 给 root 设密码（`root`）→ `sync` → `reboot -f` → GRUB 3 秒自动过。

> 坑：在这台 TCG 虚拟机上别用 `sfdisk` + 重定向 / 管道喂输入——VNC 手工打字时 shift 字符
> （`+`、`>`、`|`）不一定打得出来（见第四节「VNC 打字的坑」）；纯字母 / 数字 / 回车的
> 交互式 `fdisk` 最稳。分区表问「是否移除 ext4 签名」一定答 `N`，答 `Y` 会把文件系统
> 签名抹掉。

## 二、pacman 装 XFCE 桌面（279 包）

正常引导进系统后，用 `root` 在控制台登录（或走 SSH 的 `alarm`——见第四节）。先
`pacman -Sy` 确认镜像可用（TUNA：`http://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/$arch/$repo`，
网卡 `enp0s4` 10.0.2.15/24，user 模式 NAT）。然后：

```bash
pacman -Syu --noconfirm xfce4 lightdm lightdm-gtk-greeter xorg-server xorg-xinit \
  xf86-input-libinput mesa ttf-dejavu noto-fonts-cjk
systemctl enable lightdm
systemctl set-default graphical.target
```

- 下载 731 MiB（约 2.2 MB/s、31 分钟），装 279 个包（Total Installed Size 2019 MiB）；
  `mkinitcpio` 顺带为 7.4.0-3-aarch64-ARCH 重新生成 initramfs（内核 / firmware 一起升到
  7.4.0-3）。会留下几个 `.pacnew`（mirrorlist、tpm2-tss 等），没动。
- `systemctl enable lightdm` 建出 `display-manager.service → lightdm.service` 符号链接；
  `systemctl set-default graphical.target` 把 `default.target` 指过去。
- `reboot` 后约 4 分钟 VNC 出现 LightDM 登录界面（用户名 `alarm` 已填、光标在密码框）→
  输 `alarm` 回车 → 约 1 分钟画出 XFCE 4.20 桌面（见上方截图）。`ps` 里
  `xfce4-session` / `xfwm4` / `xfdesktop` / `xfce4-panel` / `xfconfd` 在跑，
  `/tmp/.X11-unix/X0` 存在。
- 中文字体用 `noto-fonts-cjk`（界面是英文的，中文用于显示文件 / 网页）。
- 时区：`su -`（root 密码 `root`）后 `timedatectl set-timezone Asia/Shanghai` →
  `Time zone: Asia/Shanghai (CST, +0800)`。

## 三、TCG 下的真实耗时（心理预期）

| 动作 | 实测 |
| --- | --- |
| 开机到 `archlinuxvm login:` 提示符 | 约 3–4 分钟 |
| 登录 PAM 校验返回 | 可能要 20–60 秒（等提示符出来再敲，别急着连敲） |
| `pacman -Syu` 下 731 MiB + 装 279 包 | 约 31 分钟（2.2 MB/s） |
| LightDM 出现后登录 → XFCE 桌面画全 | 约 1 分钟 |

客机里 X 在 **vt7**：切控制台用 Ctrl+Alt+F2，切回 X 用 Ctrl+Alt+F7（keysym `0xFFE3` +
`0xFFC4`）。切换瞬间的 `Display output is not active.` 是 systemd 控制台切换的正常提示。

## 四、无 App 的手工调试通道（adb shell 直接起 QEMU）

场景：手机在口袋 / 锁屏——这台机器的 `mUserActivityTimeoutOverrideFromWindowManager=10000`
（亮屏 10 秒就熄），`input keyevent 26` / `swipe` / `wm dismiss-keyguard` 都解不了，焦点
恒在 NotificationShade——App 界面点不了，但 adb 还在。这时可以绕开 App，用 adb shell
直接起和 App 同一套参数的 QEMU：

1. 从最近一次运行记录抄 argv：
   `/storage/emulated/0/Android/data/dev.pocketvm.debug/files/vms/<id>/logs/run-*.json`
   的 `argv` 字段。native 库目录 `/data/app/~~<hash>/dev.pocketvm.debug-<hash>/lib/arm64`
   每次重装 APK 都会换 hash，要现查。
2. 写一个 `/data/local/tmp/launch-arch.sh`（`nohup` 后台跑；`$LIB`、`$VF`、`$VM` 按上面
   的路径替换）：

   ```sh
   LIB=/data/app/~~<hash>/dev.pocketvm.debug-<hash>/lib/arm64
   export LD_LIBRARY_PATH=$LIB
   VF=/storage/emulated/0/Android/data/dev.pocketvm.debug/files
   VM=$VF/vms/<vm-id>
   nohup /system/bin/taskset fc $LIB/libqemu-system-aarch64.so -name Arch \
     -machine virt,highmem=on,gic-version=3 -cpu max -smp 8 -m 8192 \
     -accel tcg,thread=multi,tb-size=512 -monitor none -rtc base=localtime \
     -L $VF/qemu/share \
     -drive if=pflash,format=raw,unit=0,readonly=on,file=$VF/firmware/QEMU_EFI-2026.11-TPM2-RELEASE.fd \
     -drive if=pflash,format=raw,unit=1,file=$VM/vars.fd \
     -device virtio-gpu-pci -device qemu-xhci,id=xhci \
     -device usb-kbd,bus=xhci.0 -device usb-tablet,bus=xhci.0 \
     -drive if=none,id=disk0,format=qcow2,cache=writeback,discard=unmap,file=$VM/disk.qcow2 \
     -device virtio-blk-pci,drive=disk0,bootindex=2 \
     -netdev user,id=net0 -device virtio-net-pci,netdev=net0 \
     -object rng-random,filename=/dev/urandom,id=rng0 -device virtio-rng-pci,rng=rng0 \
     -vnc 127.0.0.1:0 \
     -qmp tcp:127.0.0.1:4444,server=on,wait=off \
     -serial tcp:127.0.0.1:5555,server=on,wait=off \
     -boot order=c > /data/local/tmp/arch-qemu.log 2>&1 &
   ```

   App 本来把 QMP / 串口挂成 unix socket（`/data/user/0/dev.pocketvm.debug/files/internal/run/<id>.sock`），
   手工起时把 socket 放 `/data/local/tmp/` 会被 SELinux 拒（`Permission denied`），所以这里
   改用 `tcp:127.0.0.1:4444` / `tcp:127.0.0.1:5555`。
3. 端口转出来（adb 里常有一个 `emulator-5554 offline` 干扰，**adb 命令一律带
   `-s <无线调试地址>`**）：

   ```
   adb -s <device> forward tcp:15900 tcp:5900    # VNC（原有）
   adb -s <device> forward tcp:14444 tcp:4444    # QMP
   adb -s <device> forward tcp:15555 tcp:5555    # 串口
   adb -s <device> forward tcp:12222 tcp:2222    # SSH（客机侧 22）
   ```
4. QMP：连 `127.0.0.1:14444`，先发 `{"execute":"qmp_capabilities"}`，之后可用
   `query-status`、`system_reset`、`system_powerdown`，以及开 SSH 端口转发：

   ```json
   {"execute":"human-monitor-command","arguments":{"command-line":"hostfwd_add net0 tcp:127.0.0.1:2222-:22"}}
   ```
5. SSH：`ssh -p 12222 alarm@127.0.0.1`（密码 `alarm`）。**root 不能直接走 SSH**（sshd 默认
   `PermitRootLogin prohibit-password`，日志报 `password check failed for user (root)`）；
   要 root 就 `su -`（密码 `root`），或切到 VNC 的 tty2 登录。

### VNC：不装客户端也能抓帧 / 发键盘

用一台 PowerShell 脚本直接按 RFB 3.8 连 `127.0.0.1:15900` 即可（当时的脚本没入库，思路如下）：

| 脚本 | 作用 | 例子 |
| --- | --- | --- |
| `rfb-grab2.ps1` | 抓一帧存 png / jpg | `-Port 15900 -Out x.png -TimeoutMs 5000` |
| `rfb-key.ps1` | 敲一个键（keysym） | `-Keysym 0xFF0D`（Enter） |
| `rfb-type.ps1` | 逐字符打字 | `-Text 'root' -CharDelayMs 150` |
| `rfb-combo.ps1` | 组合键（须数组传参） | `-Combo @(0xFFE3,0x78)`（Ctrl+X） |
| `rfb-spam.ps1` | 连按（停住 GRUB 倒计时） | `-Keysym 0xFF54 -IntervalMs 250 -Count 240` |

常用 keysym：Enter `0xFF0D`、Down `0xFF54`、End `0xFF57`、Ctrl `0xFFE3`、Alt `0xFFE9`、
Shift `0xFFE1`、F2 `0xFFBF`、F7 `0xFFC4`；字母 `e` 是 `0x65`。

**VNC 打字的坑**：`rfb-type.ps1` 把字符的 ASCII 码直接当 keysym 发，shift 字符会丢——
`+` 打成 `=`、`>` 打成 `.`、`|` 打成 `\`。所以 VNC 里输命令优先用纯字母 / 数字 / 回车；
别依赖敲 `+`、`>`、`|`。

**「VNC 32×88」是抓帧脚本的 bug**：脚本里 `[byte] -shl 8` 被 PowerShell 截断成 32，
读出来的宽高是错的；App 内置 VNC 一直是 800×600（与 QEMU / App 无关）。

### 收尾：把 VM 交回 App

- 手工起的 QEMU **不在 App 的状态机里**：App 界面显示「已退出」，在 App 里点启动会撞
  端口（VNC 5900 等）。跑完先在客机里正常关机（`systemctl poweroff`，或 QMP
  `system_powerdown`），确认手机上的 `libqemu-system-aarch64.so` 进程已退出，再
  `adb -s <device> forward --remove tcp:<端口>` 清掉临时转发。
- `disk.qcow2` 的属主是 shell（`-rw-rw---- shell ext_data_rw`），与 App 同组可读写。
  **未复验**：手工改过磁盘之后由 App 自己再启动这块盘（FUSE 属主按进程虚拟化，理论上
  没问题）；点一次 App 的「启动」即可确认。

## 五、16 KB 页宿主机上的 Arch 客机

- 宿主（Android）页大小只影响 PocketVM 自己 `.so` 的 ELF 对齐，**不影响客机内核**：Arch Linux ARM 客机仍跑自己的 4 KB 页内核，不需要为 16 KB 宿主重装客机。
- 若在 16 KB 宿主上 App 里 QEMU 起不来：先看诊断包 `device.txt` 的 `pageSizeKb=` 与 `qemu-probe.txt`，再按 [troubleshooting.md](troubleshooting.md)「16 KB 页设备（Android 15+）」检查 `jniLibs` 18 个 `.so` 是否通过 `scripts/elf-page-align.py --verify`；客机自身崩溃/桌面问题按本文的串口与 QMP 方法查，不要把宿主页大小当成客机根因。
- 目前**没有 16 KB 真机证据**（小米 14 Pro 是 4 KB 内核），这条手工通道只在 4 KB 宿主上复验过。