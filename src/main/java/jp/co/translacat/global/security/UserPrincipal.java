package jp.co.translacat.global.security;

/** 共通認証で検証されたセッションの主体。 */
public record UserPrincipal(Long id, String authority, String auditor) {
    /** 既存のコントローラーに安定したアカウント ID を提供する。 */
    public Long getId() {
        return id;
    }
}
