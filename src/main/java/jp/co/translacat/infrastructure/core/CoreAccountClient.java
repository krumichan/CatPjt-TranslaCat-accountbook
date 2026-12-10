package jp.co.translacat.infrastructure.core;

import java.net.URI;
import java.time.Duration;
import java.util.Set;
import jp.co.translacat.domain.accountbook.common.account.AccountDirectory;
import jp.co.translacat.domain.accountbook.common.account.AccountIdentity;
import jp.co.translacat.global.security.UserPrincipal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/** 共通認証とアカウント参照を Core の内部 HTTP 境界へ接続する。 */
@Component
public class CoreAccountClient implements AccountDirectory {
    private static final Set<String> AUTHORITIES = Set.of("ROLE_USER", "ROLE_ADMIN");
    private final RestClient client;

    /**
     * Core の内部 URL に接続・読み取りの期限を設定し、各リクエストにサービス資格情報を付与する。
     * @param url Core の内部 API のベース URL。
     * @param apiKey Core が確認するサービス用 API キー。
     * @throws IllegalArgumentException API キーが空の場合。
     */
    public CoreAccountClient(@Value("${accountbook.core.url}") URI url,
            @Value("${accountbook.core.api-key}") String apiKey) {
        if (apiKey.isBlank()) {
            throw new IllegalArgumentException("Core API key is required");
        }

        // 認証や照会が Core の応答を無期限に待たないよう、クライアント生成前に接続と読み取りの期限を設定する。
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(3));
        client = RestClient.builder()
                .baseUrl(url.toString())
                .requestFactory(factory)
                .defaultHeader("X-API-KEY", apiKey)
                .build();
    }

    /**
     * 現行セッションを Core で照合し、アカウント ID・権限・監査名を取り出す。
     * @param authorization 呼び出し元の Authorization ヘッダー値。
     * @return 検証済みアカウントの認証主体。
     * @throws SessionRejected Core が 401 または 403 を返した場合。
     * @throws CoreUnavailable Core が応答しない、または応答の ID・権限が不正な場合。
     */
    public UserPrincipal authenticate(String authorization) {
        try {
            // 現在の有効性を確認するため、元の認証値を転送し、キャッシュの使用前に再検証を求める。
            SessionIdentity identity = client.get().uri("/internal/v1/auth/session")
                    .header(HttpHeaders.AUTHORIZATION, authorization)
                    .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                    .retrieve().body(SessionIdentity.class);

            // ID を確認してから権限を解釈する。旧応答の未指定の権限は通常ユーザーとして扱う。
            if (identity == null || identity.userId() == null || identity.userId() <= 0) {
                throw new CoreUnavailable();
            }
            String authority = identity.authority() == null ? "ROLE_USER" : identity.authority();
            if (!AUTHORITIES.contains(authority)) {
                throw new CoreUnavailable();
            }
            return new UserPrincipal(identity.userId(), authority, identity.auditor());

        } catch (RestClientResponseException e) {
            // Core が明示的に拒否した場合だけセッションの拒否として扱う。
            int status = e.getStatusCode().value();
            if (status == 401 || status == 403) {
                throw new SessionRejected(status);
            }
            throw new CoreUnavailable();
        } catch (RestClientException e) {
            throw new CoreUnavailable();
        }
    }

    /** 内部 ID でアカウントを照会する。未登録または別の ID を返す応答は依存先の異常として報告する。 */
    @Override
    public AccountIdentity getById(Long id) {
        AccountIdentity result = lookup("/internal/v1/accountbook/accounts/{id}", id);
        if (result == null || !id.equals(result.id())) {
            throw new CoreUnavailable();
        }
        return result;
    }

    /** 公開 ID で照会し、未登録なら null を返す。応答の公開 ID が要求と異なる場合は CoreUnavailable を送出する。 */
    @Override
    public AccountIdentity findByPublicId(String publicId) {
        AccountIdentity result = lookup("/internal/v1/accountbook/accounts/by-public-id/{id}", publicId);
        if (result != null && !publicId.equals(result.publicId())) {
            throw new CoreUnavailable();
        }
        return result;
    }

    /** Core で対象アカウントの状態を確認する。存在しないアカウントは false、検証不能な応答は CoreUnavailable として報告する。 */
    @Override
    public boolean isActive(long userId) {
        try {
            AccountStatus result = client.get().uri("/internal/v1/accountbook/accounts/{id}/status", userId)
                    .retrieve().body(AccountStatus.class);

            // 応答を別アカウントに適用しないよう ID と状態を両方検証する。
            if (result == null
                    || result.userId() == null
                    || result.userId() != userId
                    || result.active() == null) {
                throw new CoreUnavailable();
            }
            return result.active();
        } catch (RestClientResponseException error) {
            if (error.getStatusCode().value() == 404) {
                return false;
            }
            throw new CoreUnavailable();
        } catch (RestClientException error) {
            throw new CoreUnavailable();
        }
    }

    private record AccountStatus(Long userId, Boolean active) {
    }

    // 検索における未登録の公開 ID と依存障害を区別する。
    private AccountIdentity lookup(String path, Object value) {
        try {
            AccountIdentity identity = client.get().uri(path, value).retrieve().body(AccountIdentity.class);

            // 404 以外では、照会の呼び出し元が使う識別項目が揃った場合にだけ応答を渡す。
            if (identity == null || identity.id() == null || identity.id() <= 0
                    || identity.publicId() == null || identity.username() == null) {
                throw new CoreUnavailable();
            }
            return identity;
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) {
                return null;
            }
            throw new CoreUnavailable();
        } catch (RestClientException e) {
            throw new CoreUnavailable();
        }
    }

    private record SessionIdentity(Long userId, String authority, String auditor) {
    }

    /** Core がセッションを拒否した。 */
    public static class SessionRejected extends RuntimeException {
        private final int status;

        private SessionRejected(int status) {
            this.status = status;
        }

        /** Core が返した HTTP エラーステータス。 */
        public int status() {
            return status;
        }
    }

    /** 共通アカウント契約の応答を取得または検証できなかった。 */
    public static class CoreUnavailable extends AccountDirectory.Unavailable {
    }
}
