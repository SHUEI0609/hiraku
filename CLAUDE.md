# 引き継ぎメモ：ひらく 3.0（ShapeScan）

物体の周りを一周しながらスマホで撮影する。Macが3D復元して基本形（直方体・円柱・円すい・円すい台・三角柱）に当てはめる。解析後にもう1枚物体を撮ると、Macがその写真のカメラ位置を求め、アプリが写真の物体の上に立体を重ねて展開図へ開くアニメーションを見せる。

- 端末：Redmi 12 5G（Android）。サーバー：MacBook Air M5（Python）。同じWi-Fi内でHTTP通信する。
- 元の仕様は `docs/ShapeScan_v3_spec.md`。方針は「見た目の成功より形の忠実さ」「成功を装わない」「未検証は未検証と書く」。
- ユーザーとのやり取りは日本語。アプリの文言も日本語。

## 構成

```
android/   Androidアプリ「ひらく 3.0」（Kotlin + Jetpack Compose + CameraX）
mac/       Macサーバー（Python 3、ポート8766、start.command で起動）
  bench/   合成画像のベンチ（kinds.py：形の判定、tiltbench.py：傾きあり/なし）
docs/      仕様書
.github/workflows/build.yml   push ごとに APK のビルドと Android/Mac のテストを実行
```

## ビルドとテスト

```
cd android && ./gradlew assembleDebug testDebugUnitTest   # JDK 17、Android SDK 35
cd mac && python3 -m unittest                             # 15件、約60秒
cd mac && python3 bench/kinds.py box,cylinder,cone,bottle,mug,step,square,frustum,prism 1.9,1.4,1.15
cd mac && python3 bench/tiltbench.py
```

GitHub Actions の成果物 `hiraku-apk` が `app-debug.apk`。署名鍵 `android/app/debug.keystore`（テスト用、パスワード android）を同梱しているので、どのマシンでビルドしても上書きインストールできる。

## Androidアプリ（android/app/src/main/java/jp/shapescan/）

ShapeScan 2.0（`jp.shapescan.hiraku.live17`、アプリ名「ひらく」）のAPKを逆コンパイルし、画面・文言・展開図のコードを引き継いで作り直した。applicationId は2.0と同じ。2.0の端末内推定（ML Kit）は外し、形の推定はMacに任せている。

| ファイル | 役割 |
|---|---|
| Geometry.kt | V2/V3、Mesh、ShapeKind（5種）、ShapeParameters、SolidGeometry（メッシュと展開図）。2.0から復元 |
| Unfolding.kt | 展開アニメーション（面の回転と関節）。2.0から復元 |
| Camera.kt | CameraView（Macと同じ透視投影）、ModelToWorld、Placement、Overlay.pose（写真上の配置→展開の向き） |
| UnfoldView.kt | 写真の上に形を重ねて描く。開くにつれて写真を薄くし、カメラ視点から正面の展開図へ移す。ドラッグで立体の向きを変えられる（2.0と同じ、左右で回転・上下で傾き）。3Dモードもある |
| Capture.kt | 撮影画面。ゲーム回転ベクトルで向き、加速度センサーで傾きと揺れを測り、条件がそろうと自動撮影する。`shot = true` で解析後の1枚を撮る画面になる |
| TiltMeter.kt | 重力のローパス、傾き＝asin(g_z/\|g\|)、揺れ |
| MacApi.kt | `/api/v3/reconstruct`・`/api/v3/locate` の送受信（接続5秒、読み込み180秒） |
| ScanState.kt | ViewModel（CAMERA→ANALYZING→SHOT→RESULT、12枚の写真と傾き、結果、解析後の写真 `Shot`） |
| MainActivity.kt | 画面全体。ヘッダー（2.0と同じ ← / ひらく / ⋮）、解析中、結果（2.0と同じ配置と配色：写真＋立体、スライダー、ひらく、別角度からスキャン。その他の操作はメニュー）、形と寸法の修正、接続先ダイアログ |
| NetDrawing.kt / Exports.kt | 展開図の描画、PNG/JSON保存・共有（2.0と同じJSON形式） |

自動撮影の条件：その方向がまだ撮られていない、撮影位置±8度以内、揺れ0.35未満、傾き3〜55度。12方向（30度ごと）、6枚以上で解析できる。

寸法の並び（2.0互換）：BOX [幅, 高さ, 奥行き]、CYLINDER [半径, 高さ]、CONE [底面半径, 高さ]、FRUSTUM [上面半径, 底面半径, 高さ]、PRISM [辺a, 辺b, 辺c, 柱の長さ]。

## Macサーバー（mac/）

- `server.py`：HTTPサーバー。背景分離（grabCut、12枚並列）、影の除去、`infer_orbit`。
  - `POST /reconstruct`：旧アプリ2.2向け。形式を変えないこと。
  - `POST /api/v3/reconstruct`：入力は `{"images": [base64 JPEG | null ×12], "tilt": [度 | null ×12]}`（tilt は省略可、−10〜80）。応答は kind、dimensions、mesh、overlay、scene_id。
  - `POST /api/v3/locate`：`{"scene_id", "image", "tilt", "heading"}` → `{"view": {..., "score"}}`。解析時の3D形状（`SCENES`、直近4件、メモリのみ）の輪郭が写真の輪郭に最もよく重なる向き・距離・位置を探す（`reconstruction.locate`）。
- `reconstruction.py`：視体積交差（透視投影、焦点＝長辺×0.78、96格子）。写真ごとの角度・位置・縮尺を一個抜き交差検証のIoUで補正する。
  - 傾きがあれば、写真ごとの見下ろし角＝傾き＋写り位置の補正とし、全体の補正は±4度だけ探す。傾きがなければ0〜30度を総当たりする。
  - 形の判定：輪郭の直線度が0.82を超えたら「直線的」。直方体と三角柱を写真に重ね、三角柱が0.02以上よく重なれば三角柱。直方体に決まった後で、向きと幅・奥行きを写真との重なりで微調整する（`refine_box`）。
  - 丸い物は写真の幅から上下の半径を測る。比が0.2未満なら円すい、|log比|<0.165なら円柱、半径が直線的（R²>0.9）なら円すい台、それ以外は円柱と円すいのうち良い方。
- overlay の形式と投影式は `mac/CHANGES.md` に書いてある。アプリの `CameraView.project` は同じ式。

## 現状の数値（すべて合成画像）

- 形の判定：9形状×撮影距離3通り×2回＝54回中50回正解。誤りは三角柱の近接撮影3回（→直方体）と正方形の箱の近接撮影1回（→三角柱）。
- 傾きあり/なしのIoU：平均0.824→0.849。
- 写真に重ねた直方体の一致度（傾きあり）：0.91〜0.96。
- 2.0の展開図コードとの比較：2.0のクラスと同じ入力で出力の差0。

## 未検証（最優先で確認すること）

（Android の実ビルドは GitHub Actions で成功済み：assembleDebug と testDebugUnitTest 13件）

1. **実機（Redmi 12 5G）での動作。** カメラ、センサーの向き（画面の回転、軸の符号）、自動撮影の条件、通信。
2. **実際の写真での精度。** しきい値（直線度0.82、半径比など）はすべて合成画像で決めた値。
3. M5 での処理時間（クラウドの2コアLinuxでは1回の解析が2〜3秒）。
4. 解析後の写真への重ね合わせ（`/api/v3/locate`）の実機での精度。ジャイロの向きが画面をまたいで保たれるかも未確認（Mac側は全周を探すので、ずれても破綻はしない想定）。

## 既知の弱点・次の候補

- 三角柱は近接撮影で直方体と判定されやすい（`fit_solid_to_photos` の PRISM 部分）。回転に加えて大きさも重なりで探す方法を試したが、近接撮影ではかえって悪化した。
- 凹み（マグの内側など）は輪郭だけでは復元できない。
- 焦点距離は一般的なスマホの値を仮定している（`FOCAL`）。
- 実機で問題が出たら、写真と傾きをMac側で保存して再現できるようにすると調査が楽になる（未実装）。
