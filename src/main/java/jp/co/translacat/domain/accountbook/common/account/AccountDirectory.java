package jp.co.translacat.domain.accountbook.common.account;

import java.util.List;
import java.util.Map;

/** ガケイボが利用するアカウント参照契約。 */
public interface AccountDirectory {
    /** 永続化した内部 ID でアカウントの表示情報を解決する。 */
    AccountIdentity getById(Long userId);

    /** 指定した全 ID の表示情報を返し、欠落や依存障害は例外で通知する。 */
    Map<Long, AccountIdentity> getByIds(List<Long> userIds);

    /** 招待可能なアカウントの情報を取得し、該当しなければ null を返す。 */
    AccountIdentity findByPublicId(String publicId);

    /** Core の現在の状態が ACTIVE かを確認する。接続障害は例外とする。 */
    boolean isActive(long userId);

    /** Core のレスポンスを確認できず、有効なアカウントか判断できない。 */
    class Unavailable extends RuntimeException {
    }
}