package cn.jetool.teleprompter

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * 基础练声 · 每日22分钟。
 *
 * 计划主体只做展示：不录音、不评分、不联网。
 * 顺序固定为 放松 → 气息 → 口腔舌头 → 绕口令 → 综合应用 → 收尾，绕口令已指定。
 *
 * 两个可操作项：
 * 1. 字体大小：整页按比例缩放，存 SharedPreferences("settings").warmupFontSize，下次进来沿用。
 * 2. 综合应用：材料固定为《滕王阁序》选段（约200字，切成 3 段供选）；
 *    点选后把该段存为文稿并设为当前正文，直接打开音素诊断页做发音评分。
 */
class WarmupActivity : AppCompatActivity() {

    /** 单个训练动作：name 为空表示纯要点条目 */
    private data class Item(
        val name: String = "",
        val desc: String = "",
        val material: String? = null,          // 朗诵/绕口令原文
        val subs: List<String> = emptyList(),  // 拆解动作
        val scorable: Boolean = false          // 原文是否带「练发音」跳音素诊断
    )

    private data class Block(
        val title: String,
        val items: List<Item>,
        val lead: String = "",
        val tail: String = ""
    )

    companion object {
        /** 字号基准：正文 14sp 时缩放比例为 1.0 */
        private const val BASE_SP = 14f
        private const val FONT_MIN = 12
        private const val FONT_MAX = 26
        private const val KEY_FONT = "warmupFontSize"
    }

    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    /** 参与缩放的文本与基准 sp——调字号时按比例重算，不重建页面 */
    private val sized = mutableListOf<Pair<TextView, Float>>()
    private var fontSp = BASE_SP
    private var fontLabel: TextView? = null

    private val lead =
        "每日练声计划（约22分钟，含指定绕口令）。按“放松→气息→口腔舌头→绕口令→综合应用→收尾”顺序安排，绕口令已直接指定，不用你选。"

    private val plan = listOf(
        Block(
            "一、热身放松（3分钟）",
            listOf(
                Item("深呼吸（1分钟）", "鼻吸4秒→屏息2秒→嘴呼6秒，重复5次。"),
                Item("面部与下颌放松（1分钟）", "轻按摩脸颊和咬肌，打哈欠状张口闭口5次。"),
                Item("颈肩放松（1分钟）", "缓慢转头、耸肩再放松，各5次。")
            )
        ),
        Block(
            "二、气息激活（4分钟）",
            listOf(
                Item("慢吸慢呼（1分钟）", "吸4拍，呼8拍，感受腹部起伏。"),
                Item("快吸慢呼（1分钟）", "快吸后用“嘶——”均匀呼出，尽量拉长。"),
                Item("数数（1分钟）", "一口气从1数到20，声音平稳。"),
                Item("弹发“嘿”“哈”（1分钟）", "腹部短促弹发，各10次。")
            )
        ),
        Block(
            "三、口腔与舌头训练（6分钟）",
            listOf(
                Item(
                    "咬牙朗诵（2分钟）",
                    "上下牙轻咬合，朗诵下面这段文字，先慢后快：",
                    material = "八百标兵奔北坡，炮兵并排北边跑，炮兵怕把标兵碰，标兵怕碰炮兵炮。"
                ),
                Item(
                    "舌头训练（2分钟）",
                    subs = listOf(
                        "弹舌“哒哒”30秒",
                        "舌尖顶上下唇内侧、左右脸颊，各10次",
                        "卷舌、伸舌各10次",
                        "绕舌顺时针、逆时针各5圈"
                    )
                ),
                Item("唇部训练（1分钟）", "撅唇咧唇交替10次；唇颤音“嘟噜”30秒。"),
                Item("口腔开合（1分钟）", "张口发“a—o—e—i—u—ü”，每个音夸张到位，各3遍。")
            )
        ),
        Block(
            "四、指定绕口令（5分钟）",
            listOf(
                Item("① 四是四，十是十", material = "四是四，十是十，十四是十四，四十是四十。谁能说准四十、十四、四十四，谁来试一试。", scorable = true),
                Item("② 红鲤鱼与绿鲤鱼与驴", material = "红鲤鱼家有头小绿驴叫李屡屡，绿鲤鱼家有头小红驴叫吕里里。", scorable = true),
                Item("③ 黑化肥灰化肥", material = "黑化肥发灰会挥发，灰化肥挥发会发黑。", scorable = true),
                Item("④ 扁担长板凳宽", material = "扁担长，板凳宽，扁担没有板凳宽，板凳没有扁担长。扁担绑在板凳上，板凳不让扁担绑在板凳上。", scorable = true),
                Item("⑤ 石狮寺前石狮子", material = "石狮寺前有四十四个石狮子，寺前树上结了四十四个涩柿子。", scorable = true)
            ),
            lead = "按顺序练，每段先慢读准，再逐渐加速，每段约1分钟：",
            tail = "练习要求：每段先用正常语速读2遍求准，再用较快语速读1遍求稳；读错就退回慢速重来，不硬冲速度。"
        )
    )

    /** 六、收尾放松（排在综合应用之后） */
    private val closing = Block(
        "六、收尾放松（2分钟）",
        listOf(
            Item(desc = "轻声哼鸣30秒，让声带休息。"),
            Item(desc = "喝温水，避免立刻吃冷饮或大声喊叫。"),
            Item(desc = "简单拉伸颈肩，结束。")
        )
    )

    /**
     * 五、综合应用的材料：固定用《滕王阁序》全文，按每段约 200 字切开。
     * 用户不选文章，只在段之间挑一段来练，选完直接进音素诊断评分。
     * 段数由全文长度决定（当前 4 段，170/188/186/173 字；末段另附《滕王阁诗》56 字，共 229 字），
     * 改文本时同步改这里即可。
     */
    private val tengwangPassages = listOf(
        "豫章故郡，洪都新府。星分翼轸，地接衡庐。襟三江而带五湖，控蛮荆而引瓯越。物华天宝，龙光射牛斗之墟；人杰地灵，徐孺下陈蕃之榻。雄州雾列，俊采星驰。台隍枕夷夏之交，宾主尽东南之美。都督阎公之雅望，棨戟遥临；宇文新州之懿范，襜帷暂驻。十旬休假，胜友如云；千里逢迎，高朋满座。腾蛟起凤，孟学士之词宗；紫电青霜，王将军之武库。家君作宰，路出名区；童子何知，躬逢胜饯。时维九月，序属三秋。潦水尽而寒潭清，烟光凝而暮山紫。",
        "俨骖騑于上路，访风景于崇阿；临帝子之长洲，得天人之旧馆。层峦耸翠，上出重霄；飞阁流丹，下临无地。鹤汀凫渚，穷岛屿之萦回；桂殿兰宫，即冈峦之体势。披绣闼，俯雕甍，山原旷其盈视，川泽纡其骇瞩。闾阎扑地，钟鸣鼎食之家；舸舰弥津，青雀黄龙之舳。云销雨霁，彩彻区明。落霞与孤鹜齐飞，秋水共长天一色。渔舟唱晚，响穷彭蠡之滨；雁阵惊寒，声断衡阳之浦。遥襟甫畅，逸兴遄飞。爽籁发而清风生，纤歌凝而白云遏。睢园绿竹，气凌彭泽之樽；邺水朱华，光照临川之笔。四美具，二难并。",
        "穷睇眄于中天，极娱游于暇日。天高地迥，觉宇宙之无穷；兴尽悲来，识盈虚之有数。望长安于日下，目吴会于云间。地势极而南溟深，天柱高而北辰远。关山难越，谁悲失路之人？萍水相逢，尽是他乡之客。怀帝阍而不见，奉宣室以何年？嗟乎！时运不齐，命途多舛。冯唐易老，李广难封。屈贾谊于长沙，非无圣主；窜梁鸿于海曲，岂乏明时？所赖君子见机，达人知命。老当益壮，宁移白首之心？穷且益坚，不坠青云之志。酌贪泉而觉爽，处涸辙以犹欢。北海虽赊，扶摇可接；东隅已逝，桑榆非晚。",
        "孟尝高洁，空余报国之情；阮籍猖狂，岂效穷途之哭！勃，三尺微命，一介书生。无路请缨，等终军之弱冠；有怀投笔，慕宗悫之长风。舍簪笏于百龄，奉晨昏于万里。非谢家之宝树，接孟氏之芳邻。他日趋庭，叨陪鲤对；今兹捧袂，喜托龙门。杨意不逢，抚凌云而自惜；钟期既遇，奏流水以何惭？呜呼！胜地不常，盛筵难再；兰亭已矣，梓泽丘墟。临别赠言，幸承恩于伟饯；登高作赋，是所望于群公。敢竭鄙怀，恭疏短引；一言均赋，四韵俱成。请洒潘江，各倾陆海云尔。\n滕王高阁临江渚，佩玉鸣鸾罢歌舞。画栋朝飞南浦云，珠帘暮卷西山雨。闲云潭影日悠悠，物换星移几度秋。阁中帝子今何在？槛外长江空自流。"
    )

    private val advice = listOf(
        "第1周" to "动作求准，绕口令只求读准不求快",
        "第2–3周" to "绕口令加速，气息练习拉长时间",
        "第4周起" to "录音对比，针对读错的音专项加练"
    )

    private val note = "注意：咬牙朗诵是“轻咬”不是紧咬，下颌酸痛立即放松；嗓子干痒疼痛就暂停，多喝温水。"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fontSp = prefs.getInt(KEY_FONT, BASE_SP.toInt())
            .coerceIn(FONT_MIN, FONT_MAX)
            .toFloat()

        val screen = UiKit.build(this, getString(R.string.warmup_title)) { finish() }
        render(screen)
        screen.status.text = getString(R.string.warmup_status)
    }

    private fun render(screen: Screen) {
        val c = screen.content

        c.addView(fontBar())
        c.addView(scaled(UiKit.body(this, lead, BASE_SP), BASE_SP))
        c.addView(scaled(UiKit.hint(this, getString(R.string.warmup_hint)), 12f))

        // 一 ~ 四
        plan.forEach { block ->
            c.addView(scaled(UiKit.sectionTitle(this, block.title), 15f))
            if (block.lead.isNotBlank()) c.addView(scaled(UiKit.body(this, block.lead, BASE_SP), BASE_SP))
            block.items.forEach { item ->
                when {
                    item.name.isNotBlank() -> c.addView(itemView(item.name, item.desc))
                    item.desc.isNotBlank() -> c.addView(bulletView(item.desc))
                }
                item.material?.let { material ->
                    c.addView(materialView(material))
                    if (item.scorable) {
                        c.addView(scoreRow(getString(R.string.warmup_tw_title, item.name), material))
                    }
                }
                item.subs.forEach { c.addView(bulletView(it)) }
            }
            if (block.tail.isNotBlank()) {
                c.addView(scaled(UiKit.body(this, block.tail, 13f, UiKit.secondary(this)), 13f))
            }
        }

        // 五、综合应用
        addApplicationSection(c)

        // 六、收尾放松
        c.addView(scaled(UiKit.sectionTitle(this, closing.title), 15f))
        closing.items.forEach { item -> c.addView(bulletView(item.desc)) }

        c.addView(scaled(UiKit.sectionTitle(this, getString(R.string.warmup_advice_title)), 15f))
        advice.forEach { (period, focus) -> c.addView(UiKit.metricRow(this, period, focus)) }
        c.addView(UiKit.spacer(this, 8))
        c.addView(scaled(UiKit.body(this, note, 13f, UiKit.warn()), 13f))
    }

    // ---------- 五、综合应用 ----------

    private fun addApplicationSection(c: LinearLayout) {
        c.addView(scaled(UiKit.sectionTitle(this, "五、综合应用（2分钟）"), 15f))
        c.addView(scaled(
            UiKit.body(this, getString(R.string.warmup_tengwang_lead, tengwangPassages.size), BASE_SP),
            BASE_SP
        ))
        tengwangPassages.forEachIndexed { index, text -> c.addView(passageBlock(index, text)) }
        c.addView(bulletView("用“ma—mi—mu”做上下行音阶哼鸣，再用“a”音从中音滑到高音再滑回。"))
    }

    /** 一段《滕王阁序》：正文块 + 「字数 / 用这段练发音」行 */
    private fun passageBlock(index: Int, text: String): LinearLayout {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(materialView(text))
        box.addView(
            scoreRow(
                getString(R.string.warmup_seg_title, index + 1), text,
                getString(
                    R.string.warmup_seg_meta,
                    index + 1, tengwangPassages.size, text.count { !it.isWhitespace() }
                )
            )
        )
        return box
    }

    /** 「字数 / 用这段练发音」行：滕王阁序段落与绕口令共用，点按钮即进音素诊断 */
    private fun scoreRow(title: String, text: String, meta: String = ""): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).also { it.bottomMargin = UiKit.dp(this@WarmupActivity, 10) }
        }
        val label = meta.ifBlank { getString(R.string.warmup_text_meta, text.count { !it.isWhitespace() }) }
        row.addView(
            scaled(UiKit.hint(this, label), 12f),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        row.addView(UiKit.smallButton(this, getString(R.string.warmup_seg_action)) {
            openAccent(title, text)
        })
        return row
    }

    /**
     * 把所选段落设为「当前正文」，再打开音素诊断做发音评分。
     *
     * 音素诊断页取稿顺序是 currentScriptId → ScriptStore，取不到才用 lastText，
     * 因此这里先存成正式文稿再同步两个 key，与 MainActivity.loadScript 保持一致。
     * 同一段重复选择时复用已有文稿 id，不在文稿列表里堆重复条目。
     * 《滕王阁序》段落与绕口令都走这一条路径，只是标题不同。
     */
    private fun openAccent(title: String, text: String) {
        val existing = ScriptStore.list(this).firstOrNull { it.title == title }
        val script = Script(
            id = existing?.id ?: ScriptStore.newId(),
            title = title,
            content = text,
            updatedAt = System.currentTimeMillis()
        )
        if (!ScriptStore.save(this, script)) {
            Toast.makeText(this, "保存文稿失败，请检查存储空间", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit()
            .putString("currentScriptId", script.id)
            .putString("lastText", text)
            .apply()
        Toast.makeText(this, getString(R.string.warmup_seg_set, title), Toast.LENGTH_SHORT).show()
        startActivity(Intent(this, AccentActivity::class.java))
    }

    // ---------- 字体大小 ----------

    /** 顶部字号控件：滑动即时生效，并写入 SharedPreferences 供下次沿用 */
    private fun fontBar(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.card(this@WarmupActivity))
            setPadding(
                UiKit.dp(this@WarmupActivity, 10), UiKit.dp(this@WarmupActivity, 8),
                UiKit.dp(this@WarmupActivity, 10), UiKit.dp(this@WarmupActivity, 2)
            )
        }
        fontLabel = TextView(this).apply {
            text = getString(R.string.tv_font_label, fontSp.toInt())
            textSize = 13f
            setTextColor(UiKit.secondary(this@WarmupActivity))
        }
        val bar = SeekBar(this).apply {
            max = FONT_MAX - FONT_MIN
            progress = (fontSp.toInt() - FONT_MIN).coerceIn(0, FONT_MAX - FONT_MIN)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    applyFont(FONT_MIN + progress)
                    if (fromUser) prefs.edit().putInt(KEY_FONT, FONT_MIN + progress).apply()
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        box.addView(fontLabel)
        box.addView(bar)
        return box
    }

    /** 按「基准 sp × 比例」重算所有已登记文本，即时生效 */
    private fun applyFont(sp: Int) {
        fontSp = sp.toFloat()
        val scale = fontSp / BASE_SP
        sized.forEach { (view, base) ->
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, base * scale)
        }
        fontLabel?.text = getString(R.string.tv_font_label, sp)
    }

    /** 登记一个参与缩放的文本 */
    private fun scaled(view: TextView, baseSp: Float): TextView {
        sized += view to baseSp
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, baseSp * (fontSp / BASE_SP))
        return view
    }

    // ---------- 文本构件 ----------

    /** 动作名加粗，说明跟在后面 */
    private fun itemView(name: String, desc: String): TextView {
        val text = SpannableStringBuilder().apply {
            append(name)
            setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (desc.isNotBlank()) append("：").append(desc)
        }
        return scaled(TextView(this).apply {
            this.text = text
            setTextColor(UiKit.primary(this@WarmupActivity))
            setLineSpacing(UiKit.dp(this@WarmupActivity, 4).toFloat(), 1f)
            setPadding(0, UiKit.dp(this@WarmupActivity, 4), 0, UiKit.dp(this@WarmupActivity, 4))
        }, BASE_SP)
    }

    /** 无标题要点 / 动作拆解：缩进小圆点 */
    private fun bulletView(text: String): TextView = scaled(TextView(this).apply {
        this.text = "· $text"
        setTextColor(UiKit.secondary(this@WarmupActivity))
        setLineSpacing(UiKit.dp(this@WarmupActivity, 3).toFloat(), 1f)
        val pad = UiKit.dp(this@WarmupActivity, 12)
        setPadding(pad, UiKit.dp(this@WarmupActivity, 2), 0, UiKit.dp(this@WarmupActivity, 2))
    }, 13f)

    /** 朗诵材料 / 绕口令原文：浅底色块，和说明文字区分开 */
    private fun materialView(text: String): TextView = scaled(TextView(this).apply {
        this.text = text
        setTextColor(UiKit.primary(this@WarmupActivity))
        setBackgroundColor(UiKit.cardSoft(this@WarmupActivity))
        setLineSpacing(UiKit.dp(this@WarmupActivity, 4).toFloat(), 1f)
        gravity = Gravity.START
        setPadding(
            UiKit.dp(this@WarmupActivity, 10), UiKit.dp(this@WarmupActivity, 8),
            UiKit.dp(this@WarmupActivity, 10), UiKit.dp(this@WarmupActivity, 8)
        )
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).also {
            it.topMargin = UiKit.dp(this@WarmupActivity, 2)
            it.bottomMargin = UiKit.dp(this@WarmupActivity, 6)
        }
    }, BASE_SP)
}
