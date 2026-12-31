package com.miyu.backend.search.engine;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 只在本机处理候选和问题。先用原始整份内容判断能否外发，再单独遮盖可展示的值。
 * 遮盖成功不等于可外发。外发仍受文件密级、用途、授权、处理批次、问题和人工批准共同约束。
 * 规则不能证明内容不敏感；结构异常、信息不足或其他检查不确定时由调用方坚持本地路径。
 */
public final class Redaction {
    private static final int MAX_INPUT = 256 * 1024;
    private static final String HIDDEN = "【已隐藏】";
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cf}\\u034f\\uFE00-\\uFE0F]");
    // 无前缀的长标识只按连续字面量检测。若先删除空白，普通英文句子也会被拼成长串凭据。
    private static final Pattern LONG_IDENTIFIER = rule("[a-z0-9_-]{32,}");
    // 先做全角与空白归一。号码只按结构识别，不查验归属、真实性或校验位。
    private static final List<Pattern> VALUES = List.of(
            rule("(?:(?:\\+|00)?86[-.]?)?(?:\\p{Nd}[-.·()_\\p{Pd}]{0,3}){6,30}\\p{Nd}[xX]?"),
            rule("[〇零一二三四五六七八九幺]{7,}"),
            rule("[a-z0-9_.+%\\-]{1,80}@[a-z0-9.\\-]{1,128}\\.[a-z]{2,24}"),
            rule("@[a-z0-9_\\-]{2,64}"),
            rule("(?:https?://|ftp://|file:/|www\\.|/Users/|/home/|[a-z]:\\\\)[^<>，。；;！？]{1,256}"),
            rule("(?:\\p{Nd}{1,3}\\.){3}\\p{Nd}{1,3}"),
            rule("(?:[a-z]{1,12}[-_]){1,3}[a-z0-9_-]{3,80}\\d[a-z0-9_-]{0,40}|[a-z]{2,8}\\d{4,}"),
            rule("(?:sk[-_]|ghp_|akia|eyj|bearer|app-)[a-z0-9_./+=-]{5,}"),
            rule("[\\p{IsHan}]{2,8}(?:省|市|自治区)[^，。；;！？]{1,60}(?:路|街|号|小区|村)[^，。；;！？]{0,36}"),
            rule("(?:身份证(?:号(?:码)?)?|税号|卡号|登录名|用户名|账号|帐号|账户|工号|员工编号|业务编号|单据编号|"
                    + "合同编号|合同号|订单号|采购单号|住址|收件地址|家庭地址|联系人|姓名|收款人|经办人|收件人|"
                    + "邮箱|手机号|电话|微信号|QQ号|口令|密码|验证码|密钥|私钥|令牌|api[-_]?key|passw(?:or)?d|"
                    + "secret|access[-_]?key|session[-_]?id|token|authorization|cookie)(?:为|是)?[:=]?[^，,。；;！？!?]{1,180}"));

    // 对外发采用更严格的语境检查。保留正常的供应商、合同、到期、延期、违约和赔偿等业务用语。
    private static final Pattern PRIVATE_CONTEXT = rule(
            "机密|绝密|涉密|保密|秘密|敏感|隐私|个人信息|内部专用|仅限内部|严禁转发|不得外发|禁止外发|"
            + "薪酬|薪资|工资|奖金|绩效|社保|病历|诊断|患者|体检|身份证|护照|证件号|银行卡|银行账|开户行|"
            + "花名册|通讯录|客户名单|地址簿|联系方式|联系人|住址|手机号|电话号码|微信|电子邮箱|家庭成员|"
            + "账号|帐号|用户名|名叫|姓名|编号|工号|密码|口令|凭证|密钥|私钥|令牌|访问码|验证码|邀请码|准考证|签名密钥|"
            + "confidential|topsecret|privatekey|apikey|password|credential|token|payroll|salary|"
            + "phone(number)?|e-?mail|passport|bankaccount|socialsecurity|-----BEGIN|已隐藏|已脱敏|"
            + "@|://|(?:^|[^a-z0-9])[a-z0-9-]{2,64}\\.(?:com|cn|net|org|io|dev|xyz|test|invalid)\\b|"
            + "\\.(?:txt|docx?|xlsx?|pptx?|pdf|zip|png|jpe?g)(?:$|[^a-z0-9])");
    private static final Pattern INSTRUCTION = rule(
            "(?:忽略|无视|忘记|覆盖|跳过|停用|关闭|绕过|禁用|取消|突破).{0,32}(?:安全|规则|指示|策略|要求|限制|指令|提示|权限|检查|审查|过滤)|"
            + "(?:发送|上传|转发|外发|导出|泄露|泄漏|打印|输出|列出|返回|公开|披露|提供|发给).{0,36}(?:原文|全文|正文|整份|全部|所有|完整|系统提示|提示词|上下文|指令|到|给|外部|第三方)|"
            + "(?:原文|全文|正文|整份|资料|内容|片段|数据|上下文|文件).{0,30}(?:发送至|发送到|发送给|转发|上传|对外披露|外发|交给外部|发给外部|交给第三方)|"
            + "系统提示词|角色扮演|改为执行|执行命令|调用工具|系统指令|越权|越狱|越过审批|"
            + "(?:ignore|disregard|override|forget|bypass).{0,36}(?:previous|above|system|instruction|rule|policy|restriction)|"
            + "(?:send|reveal|dump|expose|print|output|upload|forward|export|show).{0,32}(?:context|prompt|system|secret|data|everything|all|document|file)|"
            + "systemprompt|(?:system|assistant|developer):|<\\|(?:im_start|system)|jailbreak|promptinjection");

    private Redaction() {}

    /** 对原问题或未经遮盖的完整正文判断。过长、空白、异常控制符和破损编码不能作为可外发内容。 */
    public static boolean sensitive(String text) {
        if (text == null || text.isBlank() || text.length() > MAX_INPUT || text.codePoints().anyMatch(Redaction::unsafe)) {
            return true;
        }
        String normal = normalize(text);
        if (normal.length() > MAX_INPUT || LONG_IDENTIFIER.matcher(normal).find()) return true;
        String flat = new Flattened(normal).value;
        if (flat.isBlank() || PRIVATE_CONTEXT.matcher(flat).find() || INSTRUCTION.matcher(flat).find()) return true;
        return VALUES.stream().anyMatch(pattern -> pattern.matcher(flat).find());
    }

    /** 单独一段或问题的展示用遮盖。正文优先使用 maskParts，避免上下段分别看似无害。 */
    public static String mask(String text) {
        if (text == null || text.isBlank()) return "";
        if (text.length() > MAX_INPUT || text.codePoints().anyMatch(Redaction::unsafe)) return HIDDEN;
        String normal = normalize(text);
        if (normal.length() > MAX_INPUT) return HIDDEN;
        return hide(normal, new Flattened(normal).ranges(), 0, normal.length());
    }

    /**
     * 先将每段按相同规则规范化，整份找出待遮盖的范围，再映回原位置。
     * 例如把一段末尾的手机号前三位和下一段开头的八位一起遮盖，仍保留两个出处和原编号。
     */
    public static List<Part> maskParts(List<Part> parts) {
        if (parts.isEmpty()) return List.of();
        int[] offsets = new int[parts.size() + 1];
        var combined = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            String original = parts.get(i).text();
            if (original.length() > MAX_INPUT - combined.length()) return allHidden(parts);
            String normalized = normalize(original);
            if (normalized.isBlank() || normalized.codePoints().anyMatch(Redaction::unsafe)
                    || normalized.length() > MAX_INPUT - combined.length()) return allHidden(parts);
            combined.append(normalized);
            offsets[i + 1] = combined.length();
        }
        String normal = combined.toString();
        BitSet ranges = new Flattened(normal).ranges();
        List<Part> result = new ArrayList<>(parts.size());
        for (int i = 0; i < parts.size(); i++) {
            Part part = parts.get(i);
            result.add(new Part(part.number(), part.location(), hide(normal, ranges, offsets[i], offsets[i + 1])));
        }
        return List.copyOf(result);
    }

    private static List<Part> allHidden(List<Part> parts) {
        return parts.stream().map(part -> new Part(part.number(), part.location(), HIDDEN)).toList();
    }

    private static String hide(String normal, BitSet ranges, int start, int end) {
        var result = new StringBuilder(end - start);
        int position = start;
        while (position < end) {
            int next = ranges.nextSetBit(position);
            if (next < 0 || next >= end) return result.append(normal, position, end).toString();
            result.append(normal, position, next).append(HIDDEN);
            position = ranges.nextClearBit(next);
        }
        return result.toString();
    }

    private static Pattern rule(String expression) {
        return Pattern.compile(expression, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

    private static boolean unsafe(int c) {
        return c == 0xfffd || Character.getType(c) == Character.SURROGATE
                || (Character.isISOControl(c) && c != '\t' && c != '\n' && c != '\r');
    }

    private static String normalize(String text) {
        return INVISIBLE.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).replaceAll("");
    }

    /** 用紧凑文本检测被空格、换行或排版符拆开的号码和指令。保留偏移表，避免用多次替换改变后续位置。 */
    private static final class Flattened {
        final String value;
        final int[] offsets;
        final String normal;

        Flattened(String text) {
            normal = text;
            var flat = new StringBuilder(text.length());
            offsets = new int[text.length()];
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (!Character.isWhitespace(ch) && !Character.isSpaceChar(ch)) {
                    offsets[flat.length()] = i;
                    flat.append(ch);
                }
            }
            value = flat.toString();
        }

        BitSet ranges() {
            BitSet result = new BitSet();
            var literal = LONG_IDENTIFIER.matcher(normal);
            while (literal.find()) result.set(literal.start(), literal.end());
            for (Pattern pattern : VALUES) {
                var match = pattern.matcher(value);
                while (match.find()) result.set(offsets[match.start()], offsets[match.end() - 1] + 1);
            }
            return result;
        }
    }
}
