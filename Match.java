import java.util.*;

/**
 * 新アリーナの対戦ロジック（リアルタイム型）。
 * - 移動はいつでも可能。ただし1マスごとにリソース（EN）を消費する（4方向のみ・斜めなし）
 * - ENは時間で回復する（最大10.0、毎秒+0.7）
 * - スキルは手札3枚＋山札プール方式：デッキ6スキルが山札。開始時に手札3枚を引く
 * - 手札のスキルを使う／捨てると捨て札へ行き、空いた枠にプールから1枚引く。
 *   プールが空なら捨て札をシャッフルして新しいプールにする
 * - 手札の中身は相手に見せない（相手には手札の枚数だけ伝える）
 * - スキルの使用は「手札を選んで盤面のマスをタップ」で行う。方向は自キャラから
 *   タップマスへの主軸で判定し、マスまでの距離は射程判定に使う
 * - 背後ボーナスはなし。ダメージはスキルの数値そのまま
 * 状態はすべてサーバー側で持ち、クライアントは表示と入力だけを行う。
 */
public class Match {
    static final int W = 10, H = 6;
    static final int MAX_HP = 30;
    static final int MAX_EN = 100;          // 0.1単位（100 = 10.0）
    static final int REGEN_HUNDREDTHS_PER_TICK = 7; // 100msごとに+0.07 → 毎秒+0.7（0.01単位で蓄積し0.1単位へ繰り上げ）
    static final int MOVE_COST = 5;         // 1歩（4方向1マス）= 0.5。斜め移動はなし
    static final int DISCARD_COST = 10;     // 破棄 = 1.0
    static final int HAND_SIZE = 3;         // 手札は常に3枚まで
    static final long MOVE_CD_MS = 150;

    static class Fighter {
        String name, token;
        int x, y, hp = MAX_HP, en = MAX_EN;
        int regenAccHundredths = 0; // EN回復の端数（0.01単位）
        String facing = "right";
        List<Skill> loadout = Skill.defaultLoadout();
        List<Skill> hand = new ArrayList<>();       // 手札（最大3枚）
        List<Skill> pool = new ArrayList<>();       // 山札（残り）
        List<Skill> discardPile = new ArrayList<>();// 捨て札
        long lastMoveAt = 0;
        boolean rematch = false;
        boolean cpu = false; // CPU練習モードのCPUファイター
        Fighter(String name, String token) { this.name = name; this.token = token; }
    }

    final String code;
    Fighter p1, p2;
    boolean cpuMatch = false; // CPU練習モード（p2がCPU）
    long lastCpuAt = 0;
    int cpuStuckTicks = 0; // CPUが撃てていない判断回数（手札を回す判断に使う）
    String phase = "waiting"; // waiting / fighting / finished
    String winner = null;
    final Deque<String> logs = new ArrayDeque<>();
    long lastTouched = System.currentTimeMillis();
    final Random rnd = new Random();

    Match(String code) { this.code = code; }

    synchronized void addLog(String s) {
        logs.addFirst(s);
        while (logs.size() > 6) logs.removeLast();
    }

    /** 山札を組み直し、手札3枚を引く（対戦開始・再戦時）。 */
    synchronized void initDeck(Fighter f) {
        f.pool = new ArrayList<>(f.loadout);
        Collections.shuffle(f.pool, rnd);
        f.discardPile = new ArrayList<>();
        f.hand = new ArrayList<>();
        drawUp(f);
    }

    /** 手札が3枚になるまでプールから引く。プールが空なら捨て札をシャッフルして新しいプールにする。 */
    synchronized void drawUp(Fighter f) {
        while (f.hand.size() < HAND_SIZE) {
            if (f.pool.isEmpty()) {
                if (f.discardPile.isEmpty()) break;
                f.pool = new ArrayList<>(f.discardPile);
                f.discardPile.clear();
                Collections.shuffle(f.pool, rnd);
            }
            f.hand.add(f.pool.remove(f.pool.size() - 1));
        }
    }

    synchronized void start() {
        p1.x = 1; p1.y = 2; p1.facing = "right";
        p2.x = 8; p2.y = 3; p2.facing = "left";
        cpuStuckTicks = 0; lastCpuAt = System.currentTimeMillis();
        initDeck(p1);
        initDeck(p2);
        phase = "fighting";
        addLog("対戦開始！");
    }

    synchronized void reset() {
        for (Fighter f : new Fighter[]{p1, p2}) {
            f.hp = MAX_HP; f.en = MAX_EN; f.regenAccHundredths = 0; f.rematch = false;
        }
        winner = null;
        logs.clear();
        start();
    }

    /** 100msごとの時間経過処理（EN回復：毎秒+0.7、端数は0.01単位で蓄積）。 */
    synchronized void tick() {
        if (!phase.equals("fighting")) return;
        for (Fighter f : new Fighter[]{p1, p2}) {
            if (f == null) continue;
            f.regenAccHundredths += REGEN_HUNDREDTHS_PER_TICK;
            while (f.regenAccHundredths >= 10) {
                f.regenAccHundredths -= 10;
                f.en = Math.min(MAX_EN, f.en + 1); // +0.1
            }
            if (f.en >= MAX_EN) f.regenAccHundredths = 0;
        }
    }

    /**
     * CPU練習モードの判断（サーバーのtickから呼ばれる）。
     * 600msごとに1回だけ判断し、行動は通常プレイヤーと同じ command() 経路を通す（直接操作はしない）。
     * 強さは「操作を試すための的」程度：様子見や撃ち外しも混ぜる。
     */
    synchronized void cpuAct() {
        if (!cpuMatch || p2 == null || !p2.cpu || p1 == null) return;
        if (!phase.equals("fighting")) return;
        long now = System.currentTimeMillis();
        if (now - lastCpuAt < 600) return;
        lastCpuAt = now;
        Fighter me = p2, foe = p1;

        // 1) HPが減っていて手札に回復があれば使う
        for (int i = 0; i < me.hand.size(); i++) {
            Skill s = me.hand.get(i);
            if (s.kind.equals("heal") && me.hp <= 18 && me.en >= s.cost) {
                cpuStuckTicks = 0;
                command(me, "use:" + i);
                return;
            }
        }

        boolean sameRow = me.y == foe.y, sameCol = me.x == foe.x;
        boolean inLine = sameRow || sameCol;
        int dist = Math.abs(me.x - foe.x) + Math.abs(me.y - foe.y);

        // 手札の攻撃カードの状況
        int attackIdx = -1, attackScore = -1, maxAffordableRange = 0;
        boolean hasAttackCard = false, hasAffordableAttack = false;
        for (int i = 0; i < me.hand.size(); i++) {
            Skill s = me.hand.get(i);
            if (s.kind.equals("heal")) continue;
            hasAttackCard = true;
            if (me.en >= s.cost) {
                hasAffordableAttack = true;
                maxAffordableRange = Math.max(maxAffordableRange, s.range);
                if (inLine && s.range >= dist && s.dice + s.plus > attackScore) {
                    attackScore = s.dice + s.plus;
                    attackIdx = i;
                }
            }
        }

        // 2) 射線が通り射程内の攻撃スキルがあれば打つ（完璧にはしない）
        if (attackIdx >= 0) {
            double r = rnd.nextDouble();
            if (r < 0.30) return; // 様子見で打たない回（的としての弱さ：3割）
            if (r < 0.50) {
                // 距離判断ミス：相手のいない方向へ撃って外す
                String foeDir = sameRow ? (foe.x > me.x ? "right" : "left") : (foe.y > me.y ? "down" : "up");
                String[] dirs = {"up", "down", "left", "right"};
                for (String d : dirs) {
                    if (d.equals(foeDir)) continue;
                    int tx = me.x + (d.equals("right") ? 1 : d.equals("left") ? -1 : 0);
                    int ty = me.y + (d.equals("down") ? 1 : d.equals("up") ? -1 : 0);
                    if (tx < 0 || tx >= W || ty < 0 || ty >= H) continue;
                    cpuStuckTicks = 0;
                    command(me, "use:" + attackIdx + ":" + tx + "," + ty);
                    return;
                }
                return;
            }
            cpuStuckTicks = 0;
            command(me, "use:" + attackIdx + ":" + foe.x + "," + foe.y);
            return;
        }
        // 攻撃カードはあるがENが足りない間は待つ（移動・破棄でENを浪費しない）
        if (hasAttackCard && !hasAffordableAttack) return;

        // 3) 長く撃てていない（手札が攻撃に使えない構成の）時は、たまに1枚捨てて手札を回す
        cpuStuckTicks++;
        if (cpuStuckTicks >= 8 && me.en >= DISCARD_COST + 20 && rnd.nextDouble() < 0.5) {
            int di = -1, minRange = Integer.MAX_VALUE;
            for (int i = 0; i < me.hand.size(); i++) {
                Skill s = me.hand.get(i);
                if (!s.kind.equals("heal") && s.range < minRange) { minRange = s.range; di = i; }
            }
            if (di >= 0) {
                cpuStuckTicks = 0;
                command(me, "discard:" + di);
                return;
            }
        }

        // 4) 移動：まず相手の行（y）に合わせ、次に距離を詰める。射程内に入れば止まる
        if (inLine && maxAffordableRange > 0 && dist <= maxAffordableRange) return;
        String dir;
        if (!sameRow && !sameCol) dir = foe.y < me.y ? "up" : "down";
        else if (sameRow) dir = foe.x < me.x ? "left" : "right";
        else dir = foe.y < me.y ? "up" : "down";
        command(me, "move:" + dir);
    }

    Fighter other(Fighter f) { return f == p1 ? p2 : p1; }

    /** コマンド処理。戻り値はエラーメッセージ（nullなら成功）。 */
    synchronized String command(Fighter me, String cmd) {
        if (me == null) return "プレイヤーが見つかりません";
        lastTouched = System.currentTimeMillis();
        if (cmd.equals("rematch")) {
            if (!phase.equals("finished")) return "まだ対戦中です";
            if (cpuMatch) { reset(); return null; } // CPU戦は相手の合意なしで即再戦
            me.rematch = true;
            if (p1.rematch && p2.rematch) reset();
            return null;
        }
        if (!phase.equals("fighting")) return "対戦中ではありません";
        Fighter foe = other(me);
        long now = System.currentTimeMillis();

        if (cmd.startsWith("move:")) {
            String dir = cmd.substring(5);
            if (now - me.lastMoveAt < MOVE_CD_MS) return null; // 連打は静かに無視
            if (me.en < MOVE_COST) return "ENが足りません";
            int nx = me.x, ny = me.y;
            switch (dir) {
                case "up": ny--; break;
                case "down": ny++; break;
                case "left": nx--; break;
                case "right": nx++; break;
                default: return "方向が不正です";
            }
            if (nx < 0 || nx >= W || ny < 0 || ny >= H) return "盤面の外です";
            if (foe != null && foe.x == nx && foe.y == ny) return "相手がいます";
            me.x = nx; me.y = ny; me.facing = dir;
            me.en -= MOVE_COST;
            me.lastMoveAt = now;
            return null;
        }
        // 手札を捨てる：discard:<手札番号>（番号なしは先頭）。コストEN1、捨て札へ行き1枚引く
        if (cmd.equals("discard") || cmd.startsWith("discard:")) {
            int idx = 0;
            if (cmd.startsWith("discard:")) {
                try { idx = Integer.parseInt(cmd.substring(8)); } catch (Exception e) { return "手札の指定が不正です"; }
            }
            if (idx < 0 || idx >= me.hand.size()) return "その手札はありません";
            if (me.en < DISCARD_COST) return "ENが足りません";
            me.en -= DISCARD_COST;
            Skill s = me.hand.remove(idx);
            me.discardPile.add(s);
            addLog(me.name + "は「" + s.name + "」を捨てた");
            drawUp(me);
            return null;
        }
        // スキル使用：use:<手札番号>:<x>,<y>（盤面タップ）／ use:<手札番号>（自分対象ボタンのみ）
        // 旧形式 use:<方向> は手札0番の方向打ちとして互換のため残す
        if (cmd.equals("use") || cmd.startsWith("use:")) {
            String rest = cmd.length() > 3 ? cmd.substring(4) : "";
            int idx = 0;
            Integer tx = null, ty = null;
            String legacyDir = null;
            if (!rest.isEmpty()) {
                String[] parts = rest.split(":");
                if (parts[0].equals("up") || parts[0].equals("down") || parts[0].equals("left") || parts[0].equals("right")) {
                    legacyDir = parts[0];
                } else {
                    try { idx = Integer.parseInt(parts[0]); } catch (Exception e) { return "手札の指定が不正です"; }
                    if (parts.length > 1) {
                        String[] xy = parts[1].split(",");
                        if (xy.length != 2) return "マスの指定が不正です";
                        try { tx = Integer.parseInt(xy[0]); ty = Integer.parseInt(xy[1]); }
                        catch (Exception e) { return "マスの指定が不正です"; }
                    }
                }
            }
            if (idx < 0 || idx >= me.hand.size()) return "その手札はありません";
            Skill s = me.hand.get(idx);
            if (me.en < s.cost) return "ENが足りません";
            if (s.kind.equals("heal")) {
                // 回復は自分対象：ボタンでも、自分のマスをタップしても発動する
                int h = rollDice(s.dice) + s.plus;
                me.hp = Math.min(MAX_HP, me.hp + h);
                me.en -= s.cost;
                consumeFromHand(me, idx);
                addLog(me.name + "の回復！ HPが" + h + "回復");
                return null;
            }
            if (foe == null) return "相手がいません";
            String dir;
            int dist;
            if (legacyDir != null) {
                dir = legacyDir;
                dist = 1;
            } else {
                if (tx == null) return "打つマスをタップで指定してください";
                if (tx < 0 || tx >= W || ty < 0 || ty >= H) return "盤面の外です";
                int dx = tx - me.x, dy = ty - me.y;
                if (dx == 0 && dy == 0) return "自分のマスには打てません";
                if (Math.abs(dx) >= Math.abs(dy)) { dir = dx > 0 ? "right" : "left"; dist = Math.abs(dx); }
                else { dir = dy > 0 ? "down" : "up"; dist = Math.abs(dy); }
                if (dist > s.range) return "射程外のマスです";
            }
            me.facing = dir;
            me.en -= s.cost;
            consumeFromHand(me, idx);
            int dx = dir.equals("right") ? 1 : dir.equals("left") ? -1 : 0;
            int dy = dir.equals("down") ? 1 : dir.equals("up") ? -1 : 0;
            boolean hit = false;
            for (int i = 1; i <= s.range; i++) {
                if (me.x + dx * i == foe.x && me.y + dy * i == foe.y) { hit = true; break; }
            }
            if (!hit) {
                addLog(me.name + "の" + s.name + "は外れた！");
                return null;
            }
            int dmg = rollDice(s.dice) + s.plus;
            foe.hp -= dmg;
            addLog(me.name + "の" + s.name + "！" + foe.name + "に" + dmg + "ダメージ");
            if (foe.hp <= 0) {
                foe.hp = 0;
                phase = "finished";
                winner = me.name;
                addLog(me.name + "の勝利！");
            }
            return null;
        }
        if (cmd.equals("roll")) return "ダイスは廃止されました（手札は自動で補充されます）";
        return "不明なコマンドです";
    }

    /** 使った／対象になった手札を捨て札へ送り、プールから補充する。 */
    synchronized void consumeFromHand(Fighter f, int idx) {
        Skill s = f.hand.remove(idx);
        f.discardPile.add(s);
        drawUp(f);
    }

    int rollDice(int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) sum += 1 + rnd.nextInt(6);
        return sum;
    }

    // ---- JSON ----

    String stateJson(Fighter me) {
        Fighter foe = other(me);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"code\":\"").append(code).append("\"");
        sb.append(",\"phase\":\"").append(phase).append("\"");
        sb.append(",\"winner\":").append(winner == null ? "null" : "\"" + winner + "\"");
        sb.append(",\"youAre\":").append(me == p1 ? 1 : 2);
        sb.append(",\"me\":").append(fighterJson(me, true));
        sb.append(",\"opponent\":").append(foe == null ? "null" : fighterJson(foe, false));
        sb.append(",\"logs\":[");
        boolean first = true;
        for (String l : logs) { if (!first) sb.append(","); first = false; sb.append("\"").append(esc(l)).append("\""); }
        sb.append("]}");
        return sb.toString();
    }

    String fighterJson(Fighter f, boolean self) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"name\":\"").append(f.name).append("\"");
        sb.append(",\"x\":").append(f.x).append(",\"y\":").append(f.y);
        sb.append(",\"hp\":").append(f.hp).append(",\"maxHp\":").append(MAX_HP);
        sb.append(",\"en\":").append(f.en / 10.0);
        sb.append(",\"facing\":\"").append(f.facing).append("\"");
        if (self) {
            sb.append(",\"hand\":[");
            for (int i = 0; i < f.hand.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append(f.hand.get(i).toJson());
            }
            sb.append("]");
            sb.append(",\"poolCount\":").append(f.pool.size());
            sb.append(",\"discardCount\":").append(f.discardPile.size());
            sb.append(",\"loadout\":[");
            for (int i = 0; i < f.loadout.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append(f.loadout.get(i).toJson());
            }
            sb.append("]");
        } else {
            // 相手には手札の枚数だけ。中身は見せない
            sb.append(",\"handCount\":").append(f.hand.size());
        }
        sb.append("}");
        return sb.toString();
    }

    static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
