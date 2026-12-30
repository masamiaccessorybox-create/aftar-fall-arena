import java.util.*;

/** スキル定義。デッキ6スキル＝山札として持ち込み、手札3枚＋プール方式で回す（ダイス割り当ては廃止）。 */
public class Skill {
    public final String id, name, kind; // kind: phys / magic / heal
    public final int range, cost, dice, plus, deckCost; // deckCost: 持ち込みコスト（容量制）
    /** v5：飛翔体スキルかどうか。true=弾が1マス150msで飛ぶ遠距離系、false=予備動作つきの近距離系（healは自分対象）。 */
    public final boolean projectile;
    /** v5.2：「ため」時間（ms）。攻撃スキルは使用直後ではなく、この時間だけ攻撃者がためてから発動する
     *  （遠距離はため終わりに弾を発射、近距離はため終わりにライン判定）。healは0＝即時発動。 */
    public final long windup;

    static final int DECK_CAPACITY = 20; // 持ち込み容量（全キャラ共通の叩き台。キャラ差は後付け可能）

    Skill(String id, String name, String kind, int range, int cost, int dice, int plus, int deckCost, boolean projectile, long windup) {
        this.id = id; this.name = name; this.kind = kind;
        this.range = range; this.cost = cost; this.dice = dice; this.plus = plus; this.deckCost = deckCost;
        this.projectile = projectile;
        this.windup = windup;
    }

    /** 照準の方式：healは自分、攻撃スキルは盤面タップでマス指定（方向＋距離）。 */
    String aim() { return kind.equals("heal") ? "self" : "cell"; }

    /** 既定の6スキル。持ち込みコスト合計は 2+3+3+3+5+4 = 20（容量20ちょうど）。後でキャラ／デッキ選択に差し替える前提の叩き台。
     *  v5.2：ため時間は 斬撃300／突き350／波動450／狙撃500／強撃600ms（強いスキルほど長い）。 */
    static List<Skill> defaultLoadout() {
        List<Skill> l = new ArrayList<>();
        l.add(new Skill("slash",  "斬撃", "phys",  1, 20, 1, 2, 2, false, 300));
        l.add(new Skill("thrust", "突き", "phys",  2, 20, 1, 1, 3, false, 350));
        l.add(new Skill("snipe",  "狙撃", "phys",  4, 30, 1, 0, 3, true, 500));
        l.add(new Skill("heal",   "回復", "heal",  0, 30, 1, 2, 3, false, 0));
        l.add(new Skill("heavy",  "強撃", "phys",  1, 40, 2, 0, 5, false, 600));
        l.add(new Skill("wave",   "波動", "magic", 3, 30, 1, 1, 4, true, 450));
        return l;
    }

    String toJson() {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"kind\":\"" + kind
                + "\",\"aim\":\"" + aim() + "\",\"range\":" + range + ",\"cost\":" + cost
                + ",\"dice\":" + dice + ",\"plus\":" + plus + ",\"deckCost\":" + deckCost
                + ",\"projectile\":" + projectile + ",\"windup\":" + windup + "}";
    }
}
