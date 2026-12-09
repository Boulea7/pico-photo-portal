# 拾景的声音

四段器乐和两个交互提示由 Codex 为拾景编写。曲谱、音色和环境声的源代码都在 [render.mjs](./render.mjs)。脚本从音符、衰减谐波和固定种子的滤波噪声生成 PCM，只以 FFmpeg 编码最终文件。所有声音都由程序生成，未使用参考视频音轨、歌词、录音、采样包、第三方循环或软件音色库。项目没有为这些原创作品另行授予公开许可。

| 文件 | 时长 | 内容 |
| --- | ---: | --- |
| waterfall.m4a | 21.818 秒 | 温暖的双吉他指弹、轻鼓和瀑布水声 |
| autumn.m4a | 20.000 秒 | 摇摆律动的电钢琴、低音提琴、软槌旋律、刷鼓和微弱的树叶声 |
| snow.m4a | 18.000 秒 | 三拍子的短拨弦和雪夜微风 |
| georgia.m4a | 15.000 秒 | 开放五度、远处的稀疏拨弦和山风 |
| grab.m4a | 0.340 秒 | 向上两颗木质拨音 |
| release.m4a | 0.430 秒 | 向下两颗木质拨音 |

## 重新生成

在项目根目录执行以下命令。系统需要 Node.js 和带内置 AAC 编码器的 FFmpeg。

```sh
node audio/render.mjs
```

默认输出到 `assets/audio/`。可在命令末尾传入单独的输出目录。用 Node.js 26.13.1 和 FFmpeg 9.1 独立渲染两次，六个成品的 SHA-256 各自相同。音轨采用 44.1 kHz AAC-LC，四段音乐为立体声循环，两枚交互提示为单声道。六个成品共 774,846 字节。文件解码后的配乐响度为 −22.3 至 −19.0 LUFS，最高真峰值为 −5.6 dBTP。

## 播放

浏览器从 `/assets/audio/scene-audio.js` 导入 `createSceneAudio()`。Android 使用同包的 `SceneAudio(Context)`。首次点击、按键或抓取时调用 `unlock()`。配乐只在场景放置后启用。页面和原生端保留独立的本地静音设置。

| 操作 | 调用 |
| --- | --- |
| 放置已知样片 | `setScene("waterfall")`，或传入 `autumn`、`snow`、`georgia` |
| 回到相册或显示自选照片 | `setScene(null)` |
| 抓取和放置 | `cue("grab", pan)`、`cue("release", pan)`，中心为 0，左右边缘为 −1 和 1 |
| 静音 | `setMuted(true)` 或 `setMuted(false)` |
| 查询静音设置 | 网页读取 `muted`，Android 调用 `isMuted()` |
| 应用进入后台、返回或结束 | `setActive(false/true)`，结束时网页调用 `dispose()`，Android 调用 `close()` |

场景配乐增益为 0.62，切换用 650 毫秒渐变，抓放提示仅使用左右声像范围的 32%。声音跟随系统输出和音量。网页监听可见性变化，Android 在暂时失去音频焦点时暂停或按系统请求降低音量，耳机断开时停止播放，等下一次用户操作恢复。
