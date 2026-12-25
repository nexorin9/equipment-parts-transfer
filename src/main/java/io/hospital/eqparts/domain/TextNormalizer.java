package io.hospital.eqparts.domain;

/**
 * 文本归一：院内导出里同一个键常有全角、半角、首尾空格几种写法。
 * 归一只处理「写法差异」，不改变业务含义；件号的前导零不在这里处理
 * （前导零丢失是脏数据问题，必须报出来而不是悄悄补上）。
 */
public final class TextNormalizer {

    private TextNormalizer() {
    }

    /** 去首尾空格、全角转半角、制表符与连续空格折叠为一个空格。 */
    public static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (char c : raw.toCharArray()) {
            if (c == '　') {
                sb.append(' ');
            } else if (c >= '！' && c <= '～') {
                sb.append((char) (c - 0xFEE0));
            } else {
                sb.append(c);
            }
        }
        return sb.toString().replaceAll("\\s+", " ").trim();
    }

    /** 归一后判等；null 与空串视为同一个「没有值」。 */
    public static boolean sameValue(String a, String b) {
        String na = normalize(a);
        String nb = normalize(b);
        if (na == null || na.isEmpty()) {
            return nb == null || nb.isEmpty();
        }
        return na.equals(nb);
    }

    /** 去掉件号前导零；只用于「识别出前导零丢失」，不用于补值。 */
    public static String stripLeadingZeros(String sku) {
        String s = normalize(sku);
        if (s == null || s.isEmpty()) {
            return s;
        }
        int i = 0;
        while (i < s.length() - 1 && s.charAt(i) == '0') {
            i++;
        }
        return s.substring(i);
    }
}
