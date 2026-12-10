package jp.co.translacat.global.utils;

import jp.co.translacat.global.security.UserPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;

/** ガケイボの監査カラムに記録する主体を解決する。 */
public final class SecurityUtil {
    private SecurityUtil() {
    }

    /** 既存の 50 文字の監査カラムを維持し、長い識別子は安定した ID に置き換える。 */
    /**
     * 現在の認証主体に対応する保存用の監査識別子を返す。
     * 認証済み利用者の任意の監査名は 50 文字以内の場合だけ使い、欠落時は利用者 ID、システム処理では SYSTEM を使用する。
     */
    public static String getAuditorIdentity() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof UserPrincipal principal)) {
            return "SYSTEM";
        }

        String auditor = principal.auditor();
        return auditor != null && !auditor.isBlank() && auditor.length() <= 50 ? auditor : "USER:" + principal.id();
    }
}
