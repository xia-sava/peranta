# ntfy サーバ

Peranta が中継に使う ntfy サーバの設定と起動用 compose。

ntfy 本体は Go 製の単一バイナリで、公式イメージ（`binwiederhier/ntfy`）をそのまま使う。
ビルドするものは無いので Dockerfile も無い。設定は `server.yml` を読み取り専用で
マウントするだけ。

## ファイル

| ファイル | 用途 |
|----------|------|
| `server.yml` | ntfy の設定。開発・本番で共通（環境依存の値は環境変数で上書きする） |
| `compose.yaml` | 本番。前段の TLS プロキシと external network `proxy` で繋ぐ |
| `compose.dev.yaml` | 開発用。`127.0.0.1:8090` に平文で publish する |
| `firebase/` | FCM のサービスアカウント鍵の置き場（任意・中身は gitignore 済み）。「FCM で Android を起こす」を参照 |

## 前段のリバースプロキシへの要件

ntfy はポートを publish せず、external network `proxy` を通じて前段の TLS リバースプロキシから
到達させる。**プロキシ自体はこのリポジトリでは扱わない。** 用意する側が満たすべき条件は次のとおり。

- **`peranta-ntfy` コンテナの 80 番へ振り分ける。** コンテナ名は `compose.yaml` で固定していて、
  プロキシ側の設定がこの名前を参照する。
- **プロキシも external network `proxy` に参加させる。**
- **WebSocket（Upgrade）を透過する。** 購読は常時接続で行う。
- **リクエストボディを 350MB 以上通す。** 添付 1 件あたりの上限（`server.yml` の
  `attachment-file-size-limit`）に合わせる。ここが小さいと大きなファイルの転送だけが失敗する。
- **長時間の接続をアイドルで切らない。**
- **プロキシが serve するホスト名を `.env` の `PERANTA_DOMAIN` と一致させる。** ntfy は添付を
  絶対 URL で返すため、ずれると通知は届くのに添付だけ取得できなくなる。

Caddy ならこれで足りる。証明書の取得・更新も任せられる。

```
ntfy.example.com {
	reverse_proxy peranta-ntfy:80
}
```

## 本番の立ち上げ

前提は Docker の動く Linux サーバ 1 台、ドメイン、そして上の要件を満たす前段のリバースプロキシ。
プロキシが Let's Encrypt で証明書を取るなら、**80 番が外から到達できること**も要る。

**どのポートが外から見えるかを決めるのは compose の `ports` であって、ufw ではない。**
Docker の port publish は iptables の `DOCKER-USER` チェーンで処理され、ufw のルールを迂回する。
ufw で 80/443 を許可するのは Docker を経由しない経路のためで、publish したポートは
ufw で塞いだつもりでも外から届く。公開したくないポートは publish しないか、
バインドアドレスを `127.0.0.1` に限る（`compose.dev.yaml` がその形）。

手順 2〜4 は `./setup.sh` でまとめて実行できる。何度流しても同じ状態に落ち着くので、
失敗の原因を直してから実行し直せる。トークンが表示される手順 5 だけは扱わないので、
案内に従って手で実行する。以下は各手順の内訳。

### 1. DNS を向ける

使うドメインの A レコードをサーバの IP へ向ける。

### 2. ドメインを設定する

`.env.example` をコピーして、公開するドメインを書く。

```sh
cp .env.example .env
```

```sh
PERANTA_DOMAIN=ntfy.example.com
```

この値は ntfy の `base-url` になり、添付の絶対 URL にも使われる。未設定のまま起動しようと
すると compose がエラーで止まる。`.env` は gitignore 済み。

### 3. ネットワークと前段のプロキシを用意する

ntfy とリバースプロキシは別々の compose なので、共有するネットワークを先に作る。

```sh
docker network create proxy
```

続いて、前段のリバースプロキシをこのネットワークへ参加させて起動する。設定の要件は上の節を
参照。ここまで済ませておくと、最後の疎通確認がそのまま前段を含めた確認になる。

### 4. ntfy を起動する

```sh
docker compose up -d
```

### 5. ユーザーとトークンを作る

```sh
# ユーザー作成（パスワードは安全な場所に控える）
docker compose exec -e NTFY_PASSWORD=<pw> ntfy ntfy user add peranta

# ACL: Peranta が使うトピックへの読み書きを許可する
docker compose exec ntfy ntfy access peranta "peranta-*" rw
# v0.9.0 以前から更新した Android の受信 topic（up…）のため
docker compose exec ntfy ntfy access peranta "up*" rw

# アクセストークン発行（Peranta の接続設定に使う）
docker compose exec ntfy ntfy token add peranta
```

**パスワードは 32 文字以上のランダム文字列にする。** ユーザー名 `peranta` はこの手順に固定文字列で
書かれた公開の値で、ntfy はトークンとは別にパスワードでも認証を通す。したがってパスワードの強度が
そのまま防壁の強度になり、破られると上の ACL がそのまま渡る。

**ACL は上の `peranta-*` と `up*` の 2 つだけとする。** `up*` は、v0.9.0 以前から更新した Android の
受信 topic（`up…`）のために残す。その端末はサーバを移しても同じ topic を持ち続ける。新しく参加する端末は使わない。
とくに匿名（`*`）への書き込み許可は、`auth-default-access: deny-all` の前提を崩し、ドメイン名を知るだけの
第三者が添付枠を埋められる状態を作る。

`auth-default-access: deny-all` なので、トピックの購読と publish はトークンなしには通らない。
ただし**添付は例外で、URL を知っていれば認証なしに取得できる**（ntfy の仕様）。Peranta は
添付を端末側で暗号化してから置くため、URL が漏れても中身は読めない。

発行したトークンとパスワードはリポジトリに含めないこと。

### 6. クライアントを設定する

発行したトークンとドメインを Peranta の初期設定ウィザードに入力する。以降の手順は
[`../docs/setup.md`](../docs/setup.md) を参照。

## FCM で Android を起こす

ntfy は Firebase Cloud Messaging（FCM）のサービスアカウント鍵を渡すと、publish のたびに同じ名前の
FCM topic へメッセージを送る。`auth-default-access: deny-all` なので、このメッセージに本文は載らない。
載るのは topic 名・メッセージ id・時刻・優先度だけの `poll_request` で、本文は受け手が ntfy から取りに行く。
Android はこの `poll_request` で起こされる。
鍵を渡さなければ ntfy は FCM を使わずに動き、Android は約 15 分おきの定期取得だけで受信する（通知が遅れる）。開発用の `compose.dev.yaml` も同じ書き方で鍵を受け取れ、
指定しなければ鍵を必要としない。

**FCM へのメッセージは Android 宛に限らず、すべての topic の publish について送られる。** Google には
topic 名と publish の時刻が渡る。Desktop の受信 topic には端末名が入る（`../docs/spec.md` §8）。

`compose.yaml` と `compose.dev.yaml` は、鍵の指定を `.env` から組むのに Docker Compose v2.8.0 以降の展開を使う。

### 鍵を作る

Google Cloud コンソールで、その Firebase プロジェクトにサービスアカウントを作る。ロールは
「Firebase Cloud Messaging API 管理者」だけを与える。Firebase コンソールの「サービス アカウント」から
作る鍵はプロジェクト全体を操作できるので使わない。作ったアカウントの「鍵」から JSON の鍵を作る。

### 鍵を置く

```sh
chmod 700 firebase
# 鍵を firebase/ に置き、ファイル名を .env の PERANTA_FIREBASE_KEY に書く
chmod 600 firebase/<鍵のファイル名>
docker compose up -d
```

`firebase/` は置き場としてリポジトリに含め、中身は gitignore している（無いまま起動すると Docker が
root 所有で作り、鍵を置けなくなるため）。鍵は ntfy の設定ではなく `.env` 経由の環境変数で渡すので、
`server.yml` には書かない。

**鍵の指定を誤ると ntfy 全体が起動しない。** `.env` に名前を書いたのにファイルが無いとき（`setup.sh` は
起動の前に止める）も、ファイルが鍵として読めないときも、ntfy は起動の時点で終了し、再起動を繰り返す。

鍵を作り直したときは、ファイル名が変わるなら `.env` の名前を合わせて `docker compose up -d` を、同じ名前で
置き換えたなら `docker compose restart ntfy` を実行する。ntfy は鍵を起動時にしか読まない。

## ディスクとバックアップ

**バックアップすべきなのは `data/user.db` だけ**。ユーザー・ACL・トークンが入っていて、
数 KB のまま増えない。失うとトークンと ACL を作り直すことになり、全端末の再設定が必要になる。
逆にこのファイルさえ退避しておけば、サーバはいつでも作り直せる。

`cache/` の中身（メッセージと添付）は**バックアップ不要**。いずれも保持期間を過ぎると
自動で消えるため、失っても直近のメッセージが消えるだけで自然に回復する。

**容量は放っておいてよい**。ntfy に単調増加するものは無く、定常状態で頭打ちになる。

- メッセージ（`cache.db`）: 保持は既定 24 時間。1 件あたり最大 16 KB なので合計しても数 MB
  程度。メッセージの種別（優先度など）によらず、保持は `cache-duration` に従う
- 添付（暗号化 blob）: 保持 24 時間（ntfy は添付をメッセージより長く残さないため、メッセージの
  保持と揃えている）、合計上限 2 GB（`server.yml` の
  `attachment-total-size-limit`）。ここが実質的な天井になる。
  単一の主体がこの枠を占有しないよう、`visitor-attachment-total-size-limit` を全体の 1/4 に置いている。
  1 主体が 24 時間のうちにその量を超えて添付を置こうとすると、超えた分のアップロードが拒まれる
  （保持期間切れで空けば再開する）

## 開発

ローカルでは TLS プロキシを挟まず、平文の `127.0.0.1:8090` で動かす。トークンが平文で流れるため、
バインドはループバックに限る（同じ LAN の第三者に見せない）。

```sh
docker compose -f compose.dev.yaml up -d
```

ユーザー・ACL・トークンの作り方は本番と同じ（`-f compose.dev.yaml` を付ける）。
データと発行したトークンの控えは `.local/` に置く（gitignore 済み）。

開発ビルドも TLS は既定で有効なので、このローカルの ntfy へつなぐときは設定で無効にする（Desktop は
`PERANTA_TLS=false`、Android の debug ビルドは `DEBUG_CONFIG` の `--es tls false`）。リリースビルドは HTTPS 固定。

FCM まで通して確かめるときは、本番と同じく鍵を `firebase/` に置き、`.env` の `PERANTA_FIREBASE_KEY` に
ファイル名を書いてから起動する（「FCM で Android を起こす」）。
