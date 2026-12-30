import java.util.*;

/**
 * 新アリーナの対戦ロジック（リアルタイム型）。
 * - 移動はいつでも可能。ただし1マスごとにリソース（EN）を消費する
 * - ENは時間で回復する（最大10.0、毎秒+1.0）
 * - ダイスを振る（無料）と、出た目に割り当てたスキルが「セット」される
 * - セットしたスキルを使うとEN消費。使いづらい場合はENを払って破棄し、振り直す
 * - キャラには向きがあり、背後からの攻撃はダメージ1.5倍
 * 状態はすべてサーバー側で持ち、クライアントは表示と入力だけを行う。
 */
public class Match {
    static final int W = 10, H = 6;
    static final int MAX_HP = 30;
    static final int MAX_EN = 100;          // 0.1単位（100 = 10.0）
    static final int REGEN_PER_TICK = 1;    // 100msごとに+0.1 → 毎秒+1.0
    static final int MOVE_COST = 10;        // 1マス = 1.0
    static final int DISCARD_COST = 10;     // 破棄 = 1.0
    static final long MOVE_CD_MS = 150;
    static final long ROLL_CD_MS = 500;

    static class Fighter {
        String name, token;
        int x, y, hp = MAX_HP, en = MAX_EN;
        String facing = "right";
        List<Skill> loadout = Skill.defaultLoadout();
        Skill setSkill = null;
        int lastFace = 0;
        long lastMoveAt = 0, lastRollAt = 0;
        boolean rematch = false;
        Fighter(String name, String token) { this.name = name; this.token = token; }
    }

    final String code;
    Fighter p1, p2;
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

    synchronized void start() {
        p1.x = 1; p1.y = 2; p1.facing = "right";
        p2.x = 8; p2.y = 3; p2.facing = "left";
        phase = "fighting";
        addLog("対戦開始！");
    }

    synchronized void reset() {
        for (Fighter f : new Fighter[]{p1, p2}) {
            f.hp = MAX_HP; f.en = MAX_EN; f.setSkill = null; f.lastFace = 0; f.rematch = false;
        }
        winner = null;
        start();
    }

    /** 100msごとの時間経過処理（EN回復）。 */
    synchronized void tick() {
        if (!phase.equals("fighting")) return;
        for (Fighter f : new Fighter[]{p1, p2}) {
            if (f != null) f.en = Math.min(MAX_EN, f.en + REGEN_PER_TICK);
        }
    }

    Fighter other(Fighter f) { return f == p1 ? p2 : p1; }

    /** コマンド処理。戻り値はエラーメッセージ（nullなら成功）。 */
    synchronized String command(Fighter me, String cmd) {
        if (me == null) return "プレイヤーが見つかりません";
        lastTouched = System.currentTimeMillis();
        if (cmd.equals("rematch")) {
            if (!phase.equals("finished")) return "まだ対戦中です";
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
        if (cmd.equals("roll")) {
            if (me.setSkill != null) return "すでにスキルがセットされています";
            if (now - me.lastRollAt < ROLL_CD_MS) return null;
            me.lastRollAt = now;
            me.lastFace = 1 + rnd.nextInt(6);
            me.setSkill = me.loadout.get(me.lastFace - 1);
            return null;
        }
        if (cmd.equals("discard")) {
            if (me.setSkill == null) return "セットされたスキルがありません";
            if (me.en < DISCARD_COST) return "ENが足りません";
            me.en -= DISCARD_COST;
            addLog(me.name + "は「" + me.setSkill.name + "」を破棄した");
            me.setSkill = null;
            return null;
        }
        if (cmd.equals("use") || cmd.startsWith("use:")) {
            if (me.setSkill == null) return "スキルがセットされていません";
            Skill s = me.setSkill;
            if (me.en < s.cost) return "ENが足りません";
            if (s.kind.equals("heal")) {
                int h = rollDice(s.dice) + s.plus;
                me.hp = Math.min(MAX_HP, me.hp + h);
                me.en -= s.cost;
                me.setSkill = null;
                addLog(me.name + "の回復！ HPが" + h + "回復");
                return null;
            }
            // 攻撃スキルは方向指定（スワイプ）が必須。その方向の直線上に相手がいれば命中
            String dir = cmd.startsWith("use:") ? cmd.substring(4) : "";
            if (!dir.equals("up") && !dir.equals("down") && !dir.equals("left") && !dir.equals("right")) {
                return "打つ方向をスワイプで指定してください";
            }
            if (foe == null) return "相手がいません";
            me.facing = dir;
            me.en -= s.cost;
            me.setSkill = null;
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
            boolean back = isBehind(me, foe);
            if (back) dmg = (int) Math.floor(dmg * 1.5);
            foe.hp -= dmg;
            addLog(me.name + "の" + s.name + "！" + (back ? "背後からの一撃！" : "") + foe.name + "に" + dmg + "ダメージ");
            if (foe.hp <= 0) {
                foe.hp = 0;
                phase = "finished";
                winner = me.name;
                addLog(me.name + "の勝利！");
            }
            return null;
        }
        return "不明なコマンドです";
    }

    /** 攻撃者atkが、防御者defの背後（defの向きの反対側）にいるか。 */
    boolean isBehind(Fighter atk, Fighter def) {
        switch (def.facing) {
            case "right": return atk.x < def.x;
            case "left":  return atk.x > def.x;
            case "up":    return atk.y > def.y;
            case "down":  return atk.y < def.y;
            default: return false;
        }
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
        sb.append(",\"facing\":\"").append(f.facing).append("\"");
        if (self) {
            sb.append(",\"en\":").append(f.en / 10.0);
            sb.append(",\"lastFace\":").append(f.lastFace);
            sb.append(",\"setSkill\":").append(f.setSkill == null ? "null" : f.setSkill.toJson());
            sb.append(",\"loadout\":[");
            for (int i = 0; i < f.loadout.size(); i++) {
                if (i > 0) sb.append(",");
                sb.append("{\"face\":").append(i + 1).append(",").append(f.loadout.get(i).toJson().substring(1));
            }
            sb.append("]");
        } else {
            sb.append(",\"hasSet\":").append(f.setSkill != null);
        }
        sb.append("}");
        return sb.toString();
    }

    static String esc(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
