package jp.co.translacat.global.utils;

import jp.co.translacat.global.security.UserPrincipal;
import org.springframework.security.core.context.SecurityContextHolder;

/** ガケイボの監査カラムに記録する主体を解決する。 */
public final class SecurityUtil {
    private SecurityUtil() {
    }

    /** 既存の 50 文字の監査カラムを維持し、長い識別子は安定した ID に置き換える。 */
    public static String getAuditorIdentity() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof UserPrincipal principal)) {
            return "SYSTEM";
        }
        String auditor = principal.auditor();
        return auditor != null && !auditor.isBlank() && auditor.length() <= 50 ? auditor : "USER:" + principal.id();
    }
}
