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
 * - v5：遠距離スキルは飛翔体（1マス150msで直進し、届いた時点で命中判定）。
 *   近距離スキルは予備動作（攻撃マスを予告表示し、予告時間の後に判定。その間に逃げれば当たらない。
 *   予告時間は当初250ms固定だったが、v5.2でスキルごとのため時間に置き換えた）
 * - v5：パリィ（専用ボタン）。受付400ms、コストEN2。
 *   遠距離は弾を跳ね返し、近距離は受けるダメージの50%（切り捨て）を攻撃側へ反射する
 * - v5.1：パリィのクールダウン2秒を廃止し、コストEN2のみで何度でも使えるようにした
 *   （連打するとENが枯れるのが歯止め。受付中の再押下ではENを二重に消費しない）
 * - v5.1追加：障害物。盤面に4個を点対称で固定生成する。移動不可・飛翔体を遮り、
 *   攻撃ダメージでHPが減って0で壊れる（HP10、表示はひび割れ3段階のみで数値は出さない）
 * - v5.2：全攻撃スキルに「ため」（スキルごとの時間。斬撃300／突き350／波動450／狙撃500／強撃600ms）。
 *   遠距離はため終わりに弾を発射し、ため中は狙いのラインが表示される。近距離は従来の予告時間が
 *   スキルごとのため時間になる。ため中の攻撃者は移動できず、別のスキルも使えない
 *   （ダメージを受けてもキャンセルしない）。受ける側はためを見てパリィ／回避の準備ができる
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
    // v5 パリィ／飛翔体／予備動作の数値（叩き台。本人の実機確認後に調整前提）
    static final int PARRY_COST = 20;             // EN2.0
    static final long PARRY_WINDOW_MS = 400;      // 受付時間
    // v5.1：クールダウンは廃止（コストEN2のみ。連打でENが枯れることが歯止めになる）
    static final long PROJECTILE_MS_PER_CELL = 150; // 飛翔体：1マス150ms
    // v5.2：近距離の予備動作250ms固定は廃止し、ため時間はスキルごとに持つ（Skill.windup）
    // 障害物：4個を点対称（180度回転対称）に固定配置する。初期位置とその隣接マスには置かない
    static final int OBSTACLE_MAX_HP = 10;
    static final int[][] OBSTACLE_POS = { {4, 1}, {5, 4}, {3, 3}, {6, 2} };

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
        long parryUntil = 0;    // この時刻までパリィ受付中
        boolean rematch = false;
        boolean cpu = false; // CPU練習モードのCPUファイター
        Fighter(String name, String token) { this.name = name; this.token = token; }
    }

    /** 飛翔体（遠距離スキルの弾）。パリィで跳ね返されると所有者と向きが入れ替わる。 */
    static class Projectile {
        Fighter owner;
        Skill skill;
        int x, y, dx, dy;
        int travelled = 0;      // 進んだマス数（射程で消える）
        long nextMoveAt;        // 次に1マス進む時刻
    }

    /** 近距離スキルの予備動作（予告）。resolveAt に攻撃ライン上を判定する。resolveAt は使用時刻＋スキルごとのため時間。 */
    static class PendingMelee {
        Fighter attacker, target;
        Skill skill;
        int ox, oy, dx, dy, range; // 発動時の攻撃者位置を原点とするライン
        long resolveAt;
    }

    /** v5.2：遠距離スキルの「ため」。fireAt に攻撃者の現在位置から弾を発射する。ため中は狙いのラインを表示する。 */
    static class PendingShot {
        Fighter attacker;
        Skill skill;
        int dx, dy; // 使用時に決まった発射方向（ため中に変わらない）
        long fireAt;
    }

    final String code;
    Fighter p1, p2;
    boolean cpuMatch = false; // CPU練習モード（p2がCPU）
    long lastCpuAt = 0;
    long lastCpuReactAt = 0; // CPUのパリィ／回避の反応判断用
    int cpuStuckTicks = 0; // CPUが撃てていない判断回数（手札を回す判断に使う）
    String phase = "waiting"; // waiting / fighting / finished
    String winner = null;
    final Deque<String> logs = new ArrayDeque<>();
    // v5.3：エフェクト／効果音用の構造化イベント（連番つき、直近分だけ保持）。ルールには影響しない表示専用の情報
    final Deque<String> events = new ArrayDeque<>();
    long eventSeq = 0;
    final List<Projectile> projectiles = new ArrayList<>();
    final List<PendingMelee> pendingMelees = new ArrayList<>();
    final List<PendingShot> pendingShots = new ArrayList<>();
    final int[][] obsHp = new int[W][H]; // 障害物の残HP（0=なし／壊れた）
    long lastTouched = System.currentTimeMillis();
    final Random rnd = new Random();

    Match(String code) { this.code = code; }

    synchronized void addLog(String s) {
        logs.addFirst(s);
        while (logs.size() > 6) logs.removeLast();
    }

    /** v5.3：クライアントがエフェクトと効果音を出すためのイベントを記録する（type／発生マス／数値）。 */
    synchronized void addEvent(String type, int x, int y, int v) {
        eventSeq++;
        events.addLast("{\"seq\":" + eventSeq + ",\"type\":\"" + type + "\",\"x\":" + x + ",\"y\":" + y + ",\"v\":" + v + "}");
        while (events.size() > 30) events.removeFirst();
    }

    boolean parryActive(Fighter f, long now) { return f != null && now <= f.parryUntil; }

    /** v5.2：ため中かどうか（遠距離のため待ち、または近距離の予告中）。ため中は移動も他のスキル使用もできない。 */
    boolean isCharging(Fighter f) {
        if (f == null) return false;
        for (PendingShot ps : pendingShots) if (ps.attacker == f) return true;
        for (PendingMelee pm : pendingMelees) if (pm.attacker == f) return true;
        return false;
    }

    /** ダメージ適用と勝敗判定。戻り値：対戦が終了したか。 */
    synchronized boolean applyDamage(Fighter victim, int dmg) {
        addEvent("damage", victim.x, victim.y, dmg); // v5.3：ダメージ数字用
        victim.hp -= dmg;
        if (victim.hp <= 0) {
            victim.hp = 0;
            phase = "finished";
            Fighter w = other(victim);
            winner = w.name;
            addLog(w.name + "の勝利！");
            return true;
        }
        return false;
    }

    /** 障害物へダメージ。HPが0になったら壊れて通常マスに戻る。 */
    synchronized void damageObstacle(int x, int y, int dmg) {
        if (obsHp[x][y] <= 0) return;
        addEvent("obshit", x, y, dmg); // v5.3：障害物へのダメージ数字用
        obsHp[x][y] -= dmg;
        if (obsHp[x][y] <= 0) {
            obsHp[x][y] = 0;
            addLog("障害物が壊れた！");
            addEvent("obsbreak", x, y, 0); // v5.3：破壊エフェクト用
        }
    }

    /** a と b の直線上（同行／同列の間）に障害物があるか。 */
    boolean lineBlocked(Fighter a, Fighter b) { return lineBlockedFrom(a.x, a.y, b); }

    /** 座標 (x,y) と b の直線上（同行／同列の間）に障害物があるか。 */
    boolean lineBlockedFrom(int x0, int y0, Fighter b) {
        if (x0 != b.x && y0 != b.y) return false;
        int dx = Integer.signum(b.x - x0), dy = Integer.signum(b.y - y0);
        int x = x0 + dx, y = y0 + dy;
        while (x != b.x || y != b.y) {
            if (obsHp[x][y] > 0) return true;
            x += dx; y += dy;
        }
        return false;
    }

    /**
     * CPU用BFS：障害物を避けて「相手と同行／同列で射線が通り、射程内」のマスへ向かう最初の一歩を返す。
     * そのようなマスが無ければ、相手に最も近づけるマスへの一歩を返す。すでに最適なら null。
     */
    String cpuBfsStep(Fighter me, Fighter foe, int maxRange) {
        int range = maxRange > 0 ? maxRange : 4;
        int[][] dist = new int[W][H];
        String[][] firstDir = new String[W][H];
        for (int x = 0; x < W; x++) Arrays.fill(dist[x], -1);
        ArrayDeque<int[]> q = new ArrayDeque<>();
        dist[me.x][me.y] = 0;
        q.add(new int[]{me.x, me.y});
        String[] dirs = {"up", "down", "left", "right"};
        int[] dxs = {0, 0, -1, 1}, dys = {-1, 1, 0, 0};
        while (!q.isEmpty()) {
            int[] cur = q.poll();
            for (int i = 0; i < 4; i++) {
                int nx = cur[0] + dxs[i], ny = cur[1] + dys[i];
                if (nx < 0 || nx >= W || ny < 0 || ny >= H) continue;
                if (dist[nx][ny] >= 0 || obsHp[nx][ny] > 0) continue;
                if (foe.x == nx && foe.y == ny) continue;
                dist[nx][ny] = dist[cur[0]][cur[1]] + 1;
                firstDir[nx][ny] = (cur[0] == me.x && cur[1] == me.y) ? dirs[i] : firstDir[cur[0]][cur[1]];
                q.add(new int[]{nx, ny});
            }
        }
        int bestGoalDist = Integer.MAX_VALUE, bestGoalMan = Integer.MAX_VALUE;
        String goalDir = null;
        int bestMan = Math.abs(me.x - foe.x) + Math.abs(me.y - foe.y);
        String manDir = null;
        for (int x = 0; x < W; x++) {
            for (int y = 0; y < H; y++) {
                if (dist[x][y] <= 0) continue;
                int man = Math.abs(x - foe.x) + Math.abs(y - foe.y);
                boolean firing = (x == foe.x || y == foe.y) && man <= range && !lineBlockedFrom(x, y, foe);
                if (firing && (dist[x][y] < bestGoalDist || (dist[x][y] == bestGoalDist && man < bestGoalMan))) {
                    bestGoalDist = dist[x][y]; bestGoalMan = man; goalDir = firstDir[x][y];
                }
                if (man < bestMan) { bestMan = man; manDir = firstDir[x][y]; }
            }
        }
        return goalDir != null ? goalDir : manDir;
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
        cpuStuckTicks = 0; lastCpuAt = System.currentTimeMillis(); lastCpuReactAt = 0;
        projectiles.clear();
        pendingMelees.clear();
        pendingShots.clear();
        for (int x = 0; x < W; x++) Arrays.fill(obsHp[x], 0);
        for (int[] p : OBSTACLE_POS) obsHp[p[0]][p[1]] = OBSTACLE_MAX_HP;
        initDeck(p1);
        initDeck(p2);
        phase = "fighting";
        addLog("対戦開始！");
    }

    synchronized void reset() {
        for (Fighter f : new Fighter[]{p1, p2}) {
            f.hp = MAX_HP; f.en = MAX_EN; f.regenAccHundredths = 0; f.rematch = false;
            f.parryUntil = 0;
        }
        winner = null;
        logs.clear();
        events.clear(); // v5.3：eventSeq は単調増加のまま維持する（クライアントの未処理判定が壊れないように）
        start();
    }

    /** 100msごとの時間経過処理（EN回復：毎秒+0.7、端数は0.01単位で蓄積／飛翔体と予備動作の進行）。 */
    synchronized void tick() {
        if (!phase.equals("fighting")) return;
        long now = System.currentTimeMillis();
        for (Fighter f : new Fighter[]{p1, p2}) {
            if (f == null) continue;
            f.regenAccHundredths += REGEN_HUNDREDTHS_PER_TICK;
            while (f.regenAccHundredths >= 10) {
                f.regenAccHundredths -= 10;
                f.en = Math.min(MAX_EN, f.en + 1); // +0.1
            }
            if (f.en >= MAX_EN) f.regenAccHundredths = 0;
        }
        fireShots(now);
        if (!phase.equals("fighting")) return;
        stepProjectiles(now);
        if (!phase.equals("fighting")) return;
        resolveMelees(now);
    }

    /** v5.2：ためが終わった遠距離スキルを発射する（弾を生成し、通常の飛翔体処理へ渡す）。 */
    synchronized void fireShots(long now) {
        Iterator<PendingShot> it = pendingShots.iterator();
        while (it.hasNext()) {
            PendingShot ps = it.next();
            if (now < ps.fireAt) continue;
            it.remove();
            Projectile pr = new Projectile();
            pr.owner = ps.attacker;
            pr.skill = ps.skill;
            pr.x = ps.attacker.x; pr.y = ps.attacker.y; // ため中は移動できないため使用時と同じ位置
            pr.dx = ps.dx; pr.dy = ps.dy;
            pr.nextMoveAt = now + PROJECTILE_MS_PER_CELL;
            projectiles.add(pr);
            addLog(ps.attacker.name + "は" + ps.skill.name + "を放った！");
            addEvent("shoot", ps.attacker.x, ps.attacker.y, 0); // v5.3：発射音用
        }
    }

    /** 飛翔体を時刻ベースで進める（1マス150ms）。命中・パリィ反射・消滅を判定する。 */
    synchronized void stepProjectiles(long now) {
        Iterator<Projectile> it = projectiles.iterator();
        while (it.hasNext()) {
            Projectile pr = it.next();
            boolean removed = false;
            int guard = 0;
            while (!removed && pr.nextMoveAt <= now && guard++ < 8) {
                pr.nextMoveAt += PROJECTILE_MS_PER_CELL;
                pr.travelled++;
                pr.x += pr.dx;
                pr.y += pr.dy;
                if (pr.x < 0 || pr.x >= W || pr.y < 0 || pr.y >= H) {
                    addLog(pr.owner.name + "の" + pr.skill.name + "は外れた！");
                    removed = true;
                    break;
                }
                if (obsHp[pr.x][pr.y] > 0) {
                    // 障害物が弾を遮る：障害物がダメージを受け、弾は消える（パリィで跳ね返した弾でも同じ）
                    int dmg = rollDice(pr.skill.dice) + pr.skill.plus;
                    addLog(pr.owner.name + "の" + pr.skill.name + "は障害物に命中！" + dmg + "ダメージ");
                    damageObstacle(pr.x, pr.y, dmg);
                    removed = true;
                    break;
                }
                Fighter target = other(pr.owner);
                if (target != null && target.x == pr.x && target.y == pr.y) {
                    if (parryActive(target, now)) {
                        // パリィ成功：弾を跳ね返す（所有者が入れ替わり、逆向きに飛ぶ。相手も回避／パリィ可能）
                        // 跳ね返した弾は消さず、その場から逆向きに飛ばす
                        addLog(target.name + "のパリィ！" + pr.owner.name + "の" + pr.skill.name + "を跳ね返した！");
                        addEvent("parry", target.x, target.y, 0); // v5.3：パリィ成功エフェクト／音用
                        pr.owner = target;
                        pr.dx = -pr.dx;
                        pr.dy = -pr.dy;
                        pr.travelled = 0;
                        pr.nextMoveAt = now + PROJECTILE_MS_PER_CELL;
                    } else {
                        int dmg = rollDice(pr.skill.dice) + pr.skill.plus;
                        addLog(pr.owner.name + "の" + pr.skill.name + "！" + target.name + "に" + dmg + "ダメージ");
                        applyDamage(target, dmg);
                        removed = true;
                    }
                    break;
                }
                if (pr.travelled >= pr.skill.range) {
                    addLog(pr.owner.name + "の" + pr.skill.name + "は外れた！");
                    removed = true;
                    break;
                }
            }
            if (removed) it.remove();
            if (!phase.equals("fighting")) return;
        }
    }

    /** 予備動作が終わった近距離攻撃を判定する。相手が攻撃ラインから逃げていれば当たらない。 */
    synchronized void resolveMelees(long now) {
        Iterator<PendingMelee> it = pendingMelees.iterator();
        while (it.hasNext()) {
            PendingMelee pm = it.next();
            if (now < pm.resolveAt) continue;
            it.remove();
            Fighter foe = pm.target;
            // 攻撃ラインを原点から走査し、最初にぶつかる障害物か相手に命中する（障害物が盾になる）
            boolean resolved = false;
            for (int i = 1; i <= pm.range; i++) {
                int cx = pm.ox + pm.dx * i, cy = pm.oy + pm.dy * i;
                if (cx < 0 || cx >= W || cy < 0 || cy >= H) break;
                if (obsHp[cx][cy] > 0) {
                    int dmg = rollDice(pm.skill.dice) + pm.skill.plus;
                    addLog(pm.attacker.name + "の" + pm.skill.name + "は障害物に命中！" + dmg + "ダメージ");
                    damageObstacle(cx, cy, dmg);
                    resolved = true;
                    break;
                }
                if (foe.x == cx && foe.y == cy) {
                    int dmg = rollDice(pm.skill.dice) + pm.skill.plus;
                    if (parryActive(foe, now)) {
                        int ref = dmg / 2; // 近距離パリィ反射はダメージの50%（切り捨て）
                        addLog(foe.name + "のパリィ！" + pm.attacker.name + "に" + ref + "ダメージを反射");
                        addEvent("parry", foe.x, foe.y, ref); // v5.3：パリィ成功エフェクト／音用（反射ダメージは applyDamage 側でも damage として出る）
                        applyDamage(pm.attacker, ref);
                    } else {
                        addLog(pm.attacker.name + "の" + pm.skill.name + "！" + foe.name + "に" + dmg + "ダメージ");
                        applyDamage(foe, dmg);
                    }
                    resolved = true;
                    break;
                }
            }
            if (!resolved) {
                addLog(pm.attacker.name + "の" + pm.skill.name + "は外れた！");
                continue;
            }
            if (!phase.equals("fighting")) return;
        }
    }

    /**
     * CPU練習モードの判断（サーバーのtickから呼ばれる）。
     * 反応（パリィ／回避）は150msごと、それ以外の判断は600msごとに1回だけ行い、
     * 行動は通常プレイヤーと同じ command() 経路を通す（直接操作はしない）。
     * 強さは「操作を試すための的」程度：様子見や撃ち外しも混ぜる。
     */
    synchronized void cpuAct() {
        if (!cpuMatch || p2 == null || !p2.cpu || p1 == null) return;
        if (!phase.equals("fighting")) return;
        Fighter me = p2, foe = p1;
        long nowR = System.currentTimeMillis();

        // 0) 反応：飛翔体が近づいたらたまにパリィ、近距離の予告を見たらたまに横へ逃げる
        if (nowR - lastCpuReactAt >= 150) {
            lastCpuReactAt = nowR;
            for (Projectile pr : projectiles) {
                if (pr.owner == me) continue;
                int dc = -1;
                if (pr.dx != 0 && pr.y == me.y && (me.x - pr.x) * pr.dx > 0) dc = Math.abs(me.x - pr.x);
                if (pr.dy != 0 && pr.x == me.x && (me.y - pr.y) * pr.dy > 0) dc = Math.abs(me.y - pr.y);
                if (dc >= 1 && dc <= 3 && me.en >= PARRY_COST && rnd.nextDouble() < 0.30) {
                    command(me, "parry");
                    return;
                }
            }
            for (PendingMelee pm : pendingMelees) {
                if (pm.attacker == me) continue;
                boolean onLine = false;
                for (int i = 1; i <= pm.range; i++) {
                    if (me.x == pm.ox + pm.dx * i && me.y == pm.oy + pm.dy * i) { onLine = true; break; }
                }
                if (onLine && rnd.nextDouble() < 0.40) {
                    String dir = pm.dx != 0 ? (me.y > 0 ? "up" : "down") : (me.x > 0 ? "left" : "right");
                    dir = cpuPickMove(me, foe, dir);
                    if (dir != null) command(me, "move:" + dir);
                    return;
                }
            }
            // v5.2：相手の遠距離のため（狙いのラインが自分を向いている）を見たら、たまに横へ逃げてラインから外れる
            for (PendingShot ps : pendingShots) {
                if (ps.attacker == me) continue;
                boolean onLine = (ps.dx != 0 && me.y == ps.attacker.y && (me.x - ps.attacker.x) * ps.dx > 0)
                        || (ps.dy != 0 && me.x == ps.attacker.x && (me.y - ps.attacker.y) * ps.dy > 0);
                if (onLine && rnd.nextDouble() < 0.40) {
                    String dir = ps.dx != 0 ? (me.y > 0 ? "up" : "down") : (me.x > 0 ? "left" : "right");
                    dir = cpuPickMove(me, foe, dir);
                    if (dir != null) command(me, "move:" + dir);
                    return;
                }
            }
        }

        long now = System.currentTimeMillis();
        if (now - lastCpuAt < 600) return;
        lastCpuAt = now;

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
                if (inLine && !lineBlocked(me, foe) && s.range >= dist && s.dice + s.plus > attackScore) {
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

        // 4) 移動：射線が通り射程内に入れば止まる。それ以外は障害物を避けてBFSで寄る
        //    （直線を障害物に遮られている場合は、撃たずに回り込んで別の行／列を取る）
        if (inLine && maxAffordableRange > 0 && dist <= maxAffordableRange && !lineBlocked(me, foe)) return;
        String dir = cpuBfsStep(me, foe, maxAffordableRange);
        if (dir != null) command(me, "move:" + dir);
    }

    /** CPU用：障害物マスと相手マスを避け、希望方向→もう一方の軸→全方向の順で最初に進める方向を返す。 */
    String cpuPickMove(Fighter me, Fighter foe, String desired) {
        List<String> cands = new ArrayList<>();
        cands.add(desired);
        boolean vert = desired.equals("up") || desired.equals("down");
        if (vert) cands.add(foe.x < me.x ? "left" : "right");
        else cands.add(foe.y < me.y ? "up" : "down");
        for (String d : new String[]{"up", "down", "left", "right"}) cands.add(d);
        for (String d : cands) {
            int nx = me.x + (d.equals("right") ? 1 : d.equals("left") ? -1 : 0);
            int ny = me.y + (d.equals("down") ? 1 : d.equals("up") ? -1 : 0);
            if (nx < 0 || nx >= W || ny < 0 || ny >= H) continue;
            if (obsHp[nx][ny] > 0) continue;
            if (foe != null && foe.x == nx && foe.y == ny) continue;
            return d;
        }
        return null;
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

        // パリィ：parry（受付400ms／EN2／CDなし。v5.1でCD廃止、ENが足りれば何度でも使える）
        if (cmd.equals("parry")) {
            if (parryActive(me, now)) return null; // 受付中の再押下は静かに無視し、ENを二重に消費しない
            if (me.en < PARRY_COST) return "ENが足りません";
            me.en -= PARRY_COST;
            me.parryUntil = now + PARRY_WINDOW_MS;
            addLog(me.name + "はパリィの構え！");
            return null;
        }

        if (cmd.startsWith("move:")) {
            String dir = cmd.substring(5);
            if (isCharging(me)) return null; // v5.2：ため中は移動できない（静かに無視。撃つと決めたらコミットする）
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
            if (obsHp[nx][ny] > 0) return "障害物があります";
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
        // スキル使用：use:<手札番号>:<x>,<y>（盤面タップ／手札スワイプの変換先）／ use:<手札番号>（自分対象）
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
            if (isCharging(me)) return "ため中は他のスキルを使えません"; // v5.2：ため中のスキル使用は不可（回復含む）
            if (me.en < s.cost) return "ENが足りません";
            if (s.kind.equals("heal")) {
                // 回復は自分対象：自分のマスをタップしても発動する（v5.1でスキル十字キーの真ん中ボタン＝自分用も復活）
                int h = rollDice(s.dice) + s.plus;
                me.hp = Math.min(MAX_HP, me.hp + h);
                me.en -= s.cost;
                consumeFromHand(me, idx);
                addLog(me.name + "の回復！ HPが" + h + "回復");
                addEvent("heal", me.x, me.y, h); // v5.3：回復数字／音用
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
            if (s.projectile) {
                // v5.2 遠距離：即発射せず、スキルごとのため時間だけ「ため状態」になってから弾を発射する。
                // ため中は狙いのラインが相手にも見える（パリィ／回避の準備用）
                PendingShot ps = new PendingShot();
                ps.attacker = me;
                ps.skill = s;
                ps.dx = dx; ps.dy = dy;
                ps.fireAt = now + s.windup;
                pendingShots.add(ps);
                addLog(me.name + "は" + s.name + "をためている…");
                return null;
            }
            // 近距離：スキルごとのため時間ぶん予告する。攻撃ラインを予告し、ため終わりに相手がライン上にいれば命中
            PendingMelee pm = new PendingMelee();
            pm.attacker = me;
            pm.target = foe;
            pm.skill = s;
            pm.ox = me.x; pm.oy = me.y;
            pm.dx = dx; pm.dy = dy;
            pm.range = s.range;
            pm.resolveAt = now + s.windup;
            pendingMelees.add(pm);
            addLog(me.name + "は" + s.name + "をためている…");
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
        long now = System.currentTimeMillis();
        StringBuilder sb = new StringBuilder();
        sb.append("{\"code\":\"").append(code).append("\"");
        sb.append(",\"phase\":\"").append(phase).append("\"");
        sb.append(",\"winner\":").append(winner == null ? "null" : "\"" + winner + "\"");
        sb.append(",\"youAre\":").append(me == p1 ? 1 : 2);
        sb.append(",\"me\":").append(fighterJson(me, true, now));
        sb.append(",\"opponent\":").append(foe == null ? "null" : fighterJson(foe, false, now));
        // 障害物（位置と残HPとひび段階。クライアントはHP数値を表示せず段階だけで描く）
        sb.append(",\"obstacles\":[");
        boolean firstObs = true;
        for (int x = 0; x < W; x++) {
            for (int y = 0; y < H; y++) {
                if (obsHp[x][y] <= 0) continue;
                if (!firstObs) sb.append(",");
                firstObs = false;
                int stage = obsHp[x][y] > OBSTACLE_MAX_HP * 2 / 3 ? 1 : obsHp[x][y] > OBSTACLE_MAX_HP / 3 ? 2 : 3;
                sb.append("{\"x\":").append(x).append(",\"y\":").append(y)
                  .append(",\"hp\":").append(obsHp[x][y]).append(",\"stage\":").append(stage).append("}");
            }
        }
        sb.append("]");
        // 飛翔体（所有者は自分視点の mine で表す）
        sb.append(",\"projectiles\":[");
        for (int i = 0; i < projectiles.size(); i++) {
            Projectile pr = projectiles.get(i);
            if (i > 0) sb.append(",");
            sb.append("{\"x\":").append(pr.x).append(",\"y\":").append(pr.y)
              .append(",\"dx\":").append(pr.dx).append(",\"dy\":").append(pr.dy)
              .append(",\"skill\":\"").append(pr.skill.name).append("\"")
              .append(",\"mine\":").append(pr.owner == me).append("}");
        }
        sb.append("]");
        // 近距離の予告マス（攻撃ライン）
        sb.append(",\"telegraphs\":[");
        boolean firstCell = true;
        for (PendingMelee pm : pendingMelees) {
            for (int i = 1; i <= pm.range; i++) {
                int cx = pm.ox + pm.dx * i, cy = pm.oy + pm.dy * i;
                if (cx < 0 || cx >= W || cy < 0 || cy >= H) break;
                if (!firstCell) sb.append(",");
                firstCell = false;
                sb.append("{\"x\":").append(cx).append(",\"y\":").append(cy)
                  .append(",\"mine\":").append(pm.attacker == me).append("}");
                if (obsHp[cx][cy] > 0) break; // 予告ラインも障害物で止まる（判定と同じ見え方にする）
            }
        }
        sb.append("]");
        // v5.2：ため状態（遠距離のため＋近距離の予告中）。遠距離は狙いのライン（障害物か盤面端までの直線マス）も含む
        sb.append(",\"charges\":[");
        boolean firstCharge = true;
        for (PendingShot ps : pendingShots) {
            if (!firstCharge) sb.append(",");
            firstCharge = false;
            sb.append("{\"x\":").append(ps.attacker.x).append(",\"y\":").append(ps.attacker.y)
              .append(",\"dx\":").append(ps.dx).append(",\"dy\":").append(ps.dy)
              .append(",\"skill\":\"").append(ps.skill.name).append("\"")
              .append(",\"kind\":\"shot\"")
              .append(",\"mine\":").append(ps.attacker == me)
              .append(",\"msLeft\":").append(Math.max(0, ps.fireAt - now))
              .append(",\"line\":[");
            boolean firstLine = true;
            for (int i = 1; ; i++) {
                int cx = ps.attacker.x + ps.dx * i, cy = ps.attacker.y + ps.dy * i;
                if (cx < 0 || cx >= W || cy < 0 || cy >= H) break;
                if (!firstLine) sb.append(",");
                firstLine = false;
                sb.append("{\"x\":").append(cx).append(",\"y\":").append(cy).append("}");
                if (obsHp[cx][cy] > 0) break; // ラインは障害物で止まる
            }
            sb.append("]}");
        }
        for (PendingMelee pm : pendingMelees) {
            if (!firstCharge) sb.append(",");
            firstCharge = false;
            sb.append("{\"x\":").append(pm.ox).append(",\"y\":").append(pm.oy)
              .append(",\"dx\":").append(pm.dx).append(",\"dy\":").append(pm.dy)
              .append(",\"skill\":\"").append(pm.skill.name).append("\"")
              .append(",\"kind\":\"melee\"")
              .append(",\"mine\":").append(pm.attacker == me)
              .append(",\"msLeft\":").append(Math.max(0, pm.resolveAt - now))
              .append(",\"line\":[]}");
        }
        sb.append("]");
        sb.append(",\"logs\":[");
        boolean first = true;
        for (String l : logs) { if (!first) sb.append(","); first = false; sb.append("\"").append(esc(l)).append("\""); }
        sb.append("]");
        // v5.3：エフェクト／効果音用のイベント（連番つき。クライアントは未処理ぶんだけ再生する）
        // stateJson は無同期なので、追加・削除と競合しないようイベントの直列化だけ同期ブロックで守る
        synchronized (this) {
            sb.append(",\"events\":[");
            boolean firstEv = true;
            for (String e : events) { if (!firstEv) sb.append(","); firstEv = false; sb.append(e); }
            sb.append("]");
        }
        sb.append("}");
        return sb.toString();
    }

    String fighterJson(Fighter f, boolean self, long now) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"name\":\"").append(f.name).append("\"");
        sb.append(",\"x\":").append(f.x).append(",\"y\":").append(f.y);
        sb.append(",\"hp\":").append(f.hp).append(",\"maxHp\":").append(MAX_HP);
        sb.append(",\"en\":").append(f.en / 10.0);
        sb.append(",\"facing\":\"").append(f.facing).append("\"");
        // パリィ状態は相手にも見える（読み合いのため）
        sb.append(",\"parryActive\":").append(parryActive(f, now));
        // v5.2：ため中かどうかも相手に見える（キャラの光る演出用）
        sb.append(",\"charging\":").append(isCharging(f));
        if (self) {
            // v5.1：CD廃止に伴い parryCdMs は互換のため常に0を返す（クライアントは表示に使わない）
            sb.append(",\"parryCdMs\":0");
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
