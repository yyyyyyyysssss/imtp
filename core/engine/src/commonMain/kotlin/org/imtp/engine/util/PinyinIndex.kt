package org.imtp.engine.util

/**
 * Pure-Kotlin A-Z initial letter & search index (zero JVM GBK dependency; works identically on JVM/Android/iOS).
 * Covers ASCII letters, common CJK surnames & high-frequency characters, and groups symbols/digits under "#".
 */
object PinyinIndex {
    val ALPHABET_INDEX: List<String> = listOf(
        "A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M",
        "N", "O", "P", "Q", "R", "S", "T", "U", "V", "W", "X", "Y", "Z", "#",
    )

    // High-frequency Chinese character -> initial letter mapping for pure-KMP offline indexing
    private val HANZI_GROUPS: List<Pair<Char, String>> = listOf(
        'A' to "阿啊爱安按暗案艾奥澳傲",
        'B' to "八巴把爸吧白百败班搬板半办帮包保报抱北备被本比笔必边变便标表别宾冰兵并波博伯补不步部",
        'C' to "才材财采菜参餐残层查茶察差产长常场唱超车彻陈称成城程承吃持池迟尺赤冲充虫重抽仇出初除楚处穿传船窗床创春词辞次聪从粗促存错",
        'D' to "达打大呆代带待单担丹但弹蛋当党刀导岛倒到道得德的灯登等低敌底地第弟帝典点电店掉调跌丁顶定东冬懂动都斗豆独读度渡短段断队对顿多朵躲",
        'E' to "阿鹅俄额恶饿儿而耳二",
        'F' to "发乏伐罚法翻凡烦反返范犯饭方防房访放飞非肥费分纷粉份奋丰风封峰锋逢佛否夫肤扶服福府辅付负妇附复副富",
        'G' to "该改概盖干甘肝感敢赶刚岗钢港高搞告哥歌格革隔个各给根跟更工公功攻供宫共贡勾沟狗够孤姑古谷股骨顾固故瓜刮挂怪关观官冠管馆贯惯光广归规鬼贵桂滚国果过",
        'H' to "哈孩海害含寒汉汗行航好号浩喝合何河和荷核盒贺黑很恨恒横红宏洪虹鸿候后厚呼忽胡湖虎护互户花华划滑化画话怀坏欢还环换患荒黄皇煌灰挥辉回毁会绘惠慧婚混活火伙或货获",
        'J' to "机鸡积基激及吉级即极急集几己挤计记纪技际剂季既济继寄加家嘉夹佳假价架驾间坚兼监简减检见件建剑健渐江姜将奖讲降交郊娇胶焦教较叫阶皆接节杰洁结姐解界借介今金津紧锦近进晋禁京经精惊晶景警净静镜竞竟究九久酒旧救就居局菊举矩句具巨剧据聚捐卷决绝军君均",
        'K' to "卡开凯刊看康抗考烤靠科棵颗可克刻客课肯空孔控口扣枯苦库裤夸块快宽款狂况亏昆困扩",
        'L' to "拉啦来莱兰拦蓝篮览懒烂郎朗浪劳牢老乐雷累类冷离梨黎礼李里理力历立丽利例连联怜莲廉脸练炼恋良凉梁量两亮谅辆聊辽疗料列烈猎裂林临邻淋灵铃陵零领令另流留刘龙隆楼漏露卢炉鲁陆录路鹿旅律绿乱略论罗逻络落",
        'M' to "妈麻马码玛吗买迈卖麦满慢漫忙盲猫毛矛茅茂冒帽貌么没枚梅眉煤每美妹门闷们萌盟猛梦迷谜米密秘免勉面苗描秒妙灭民敏明鸣铭命摸模魔抹末莫墨默谋某母木目牧幕墓慕",
        'N' to "拿哪那纳乃奶耐男南难囊脑闹呢内嫩能尼泥你拟逆年念娘酿鸟尿捏您宁凝牛扭纽农浓弄奴努怒女暖挪诺",
        'O' to "哦欧偶",
        'P' to "爬怕拍排牌派攀盘判叛旁胖抛跑泡陪培赔佩配喷盆朋彭鹏批披皮疲脾匹品平评凭屏瓶坡泼婆迫破扑铺普谱",
        'Q' to "七妻栖期欺漆齐其奇棋骑旗企启起气弃汽器恰千牵迁签谦前钱浅欠歉枪腔强墙抢悄敲桥乔侨巧切且亲侵琴勤青轻倾清情晴请庆穷秋丘求球区曲驱屈趋渠取去趣圈全泉权劝缺却确群",
        'R' to "然燃染让饶扰绕热人仁忍认任仍日荣容融柔肉如儒乳入软锐瑞润若弱",
        'S' to "撒洒萨三散桑丧扫嫂色森僧杀沙纱傻啥筛晒山删衫闪陕善扇伤商赏上尚烧稍少绍哨舌蛇舍设社射涉摄申伸身深神审沈甚慎升生声牲胜盛剩师诗失施狮十石时识实拾食史使始士氏世市示式事侍势视试室是适逝释收手守首寿受兽售瘦书殊舒输叔熟暑署属鼠术束述树竖数刷耍衰摔甩帅双霜爽谁水税睡顺说硕思丝私司斯死四寺似松送宋颂搜苏俗素速宿诉塑酸算虽随岁碎孙损缩所索锁",
        'T' to "他她它塔踏台抬太态泰贪摊滩坛谈弹坦叹炭探汤唐堂糖躺烫涛掏逃桃陶淘讨套特疼腾梯踢提题体替天添田甜填挑条跳贴铁厅听亭庭停挺通同铜童统痛偷头投透突图徒涂途屠土吐兔团推退吞托拖脱妥拓",
        'W' to "挖哇蛙瓦歪外弯湾玩顽丸完晚碗万汪亡王网往忘旺望危威微为围违唯维伟伪尾委卫未位味畏胃喂魏温文纹闻稳问翁窝我卧握乌污屋无吴吾武五午舞伍务物误悟雾",
        'X' to "西希吸昔析息悉惜稀溪膝习席袭洗喜戏系细瞎峡狭霞下夏仙先纤鲜闲贤弦咸显险现县限线宪陷献乡香相箱详祥想响享向项象像橡肖消宵销小晓孝校笑效些歇协邪斜鞋写泄卸谢心辛欣新薪信兴星猩行形型醒姓幸性凶兄胸雄休修羞秀绣袖虚须需徐许序叙续绪宣悬旋选学雪血寻巡询循训讯迅",
        'Y' to "压呀牙芽崖雅亚烟淹延严言岩沿炎研盐颜眼演厌宴艳验央扬羊阳杨洋养氧样邀腰摇遥咬药要耀爷也冶野业叶页夜液一伊衣医依仪宜姨移遗疑乙已以椅艺亿忆义议亦异译易疫益意毅因阴音银引饮隐印英樱鹰迎盈营影映硬拥永泳勇用优忧悠尤由邮犹油游友有又右幼诱于予余鱼娱渔与宇羽雨语玉育郁遇御愈预域欲喻裕元员园原圆援缘源远院愿约月悦阅越云匀允运晕韵",
        'Z' to "杂灾栽载再在咱暂赞脏葬遭糟早枣澡灶造噪燥责择则泽贼怎增赠扎渣闸眨炸摘宅窄债沾粘展占战站张章长掌丈仗帐胀账招昭找召兆照罩遮折哲者这浙珍真针侦诊镇阵振震争征挣睁蒸整正证政症之支汁芝枝知织肢脂值职植殖止只旨纸指址志治制质智置中忠终钟肿种仲众重周州洲舟粥轴昼皱朱珠株诸猪竹逐烛煮主嘱住助注驻柱祝著筑抓爪专砖转赚庄装壮状追准捉桌卓拙着滋资姿紫子字自宗综总纵走奏租足族阻组祖钻嘴最罪醉尊遵昨左作坐座做",
    )

    private val CHAR_TO_INITIAL: Map<Char, Char> = buildMap {
        for ((letter, chars) in HANZI_GROUPS) {
            for (ch in chars) {
                put(ch, letter)
            }
        }
    }

    fun initialLetter(text: String?): String {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) return "#"
        val ch = trimmed[0]
        return when {
            ch in 'a'..'z' -> (ch - 32).toString()
            ch in 'A'..'Z' -> ch.toString()
            else -> CHAR_TO_INITIAL[ch]?.toString() ?: "#"
        }
    }

    fun initialsKey(text: String?): String {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length)
        for (ch in trimmed) {
            when {
                ch in 'a'..'z' -> sb.append(ch.uppercaseChar())
                ch in 'A'..'Z' -> sb.append(ch)
                ch in '0'..'9' -> sb.append(ch)
                else -> CHAR_TO_INITIAL[ch]?.let { sb.append(it) }
            }
        }
        return sb.toString()
    }

    fun matches(text: String?, query: String): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return true
        val raw = text?.trim().orEmpty()
        if (raw.lowercase().contains(q)) return true
        val initials = initialsKey(raw).lowercase()
        return initials.contains(q)
    }

    fun compareDisplayNames(a: String?, b: String?): Int {
        val sa = a?.trim().orEmpty()
        val sb = b?.trim().orEmpty()
        val la = initialLetter(sa)
        val lb = initialLetter(sb)
        if (la != lb) {
            if (la == "#") return 1
            if (lb == "#") return -1
            return la.compareTo(lb)
        }
        return sa.lowercase().compareTo(sb.lowercase())
    }
}
