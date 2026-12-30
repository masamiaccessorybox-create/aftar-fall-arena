import java.util.*;

/** スキル定義。新アリーナではスキルはダイスの目（1〜6）に割り当てて持ち込む。 */
public class Skill {
    public final String id, name, kind; // kind: phys / magic / heal
    public final int range, cost, dice, plus;

    Skill(String id, String name, String kind, int range, int cost, int dice, int plus) {
        this.id = id; this.name = name; this.kind = kind;
        this.range = range; this.cost = cost; this.dice = dice; this.plus = plus;
    }

    /** 照準の方式：healは自分、攻撃スキルは直線（スワイプ方向）。将来マス指定スキルは "cell" を使う。 */
    String aim() { return kind.equals("heal") ? "self" : "line"; }

    /** 既定の6スキル（ダイス目1〜6）。後でキャラ／デッキ選択に差し替える前提の叩き台。 */
    static List<Skill> defaultLoadout() {
        List<Skill> l = new ArrayList<>();
        l.add(new Skill("slash",  "斬撃", "phys",  1, 20, 1, 2));
        l.add(new Skill("thrust", "突き", "phys",  2, 20, 1, 1));
        l.add(new Skill("snipe",  "狙撃", "phys",  4, 30, 1, 0));
        l.add(new Skill("heal",   "回復", "heal",  0, 30, 1, 2));
        l.add(new Skill("heavy",  "強撃", "phys",  1, 40, 2, 0));
        l.add(new Skill("wave",   "波動", "magic", 3, 30, 1, 1));
        return l;
    }

    String toJson() {
        return "{\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"kind\":\"" + kind
                + "\",\"aim\":\"" + aim() + "\",\"range\":" + range + ",\"cost\":" + cost
                + ",\"dice\":" + dice + ",\"plus\":" + plus + "}";
    }
}
