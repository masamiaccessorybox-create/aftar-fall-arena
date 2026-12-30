# AFTAR FALL ARENA（新アリーナ）

リアルタイム対戦ゲームの本格版プロジェクト。JDK標準のみのJavaサーバー（HTTP+WebSocket単一ポート）＋Webクライアント。

## ルール（現行の叩き台）
- 移動はいつでも可能。1マスごとにEN（リソース）を1消費
- ENは最大10、毎秒+1回復
- ダイスを振る（無料）と、出た目に割り当てたスキルがセットされる
- セットしたスキルを使うとEN消費。破棄はEN1で振り直し可
- 向きがあり、背後からの攻撃はダメージ1.5倍
- HP30、先に倒した方が勝ち

## 開発
- ローカル実行: `javac -encoding UTF-8 -d classes src/*.java` → リソースを classes にコピー → `java -cp classes ArenaServer`（PORT環境変数、既定8080）
- テスト: `python3 test_rt.py http://127.0.0.1:8080`
