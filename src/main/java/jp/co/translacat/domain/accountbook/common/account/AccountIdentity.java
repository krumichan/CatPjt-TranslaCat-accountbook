package jp.co.translacat.domain.accountbook.common.account;

/** Core が所有する安定した内部 ID と、既存の表示レスポンスに必要な公開情報。 */
public record AccountIdentity(Long id, String publicId, String username) {
}
