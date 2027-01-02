package jp.co.translacat.infrastructure.core;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jp.co.translacat.domain.accountbook.common.account.AccountDirectory;
import jp.co.translacat.domain.accountbook.common.account.AccountIdentity;
import jp.co.translacat.global.security.UserPrincipal;
import org.springframework.beans.factory.annotation.Autowired;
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
    private static final int MAX_BATCH_SIZE = 100;
    private static final Set<String> AUTHORITIES = Set.of("ROLE_USER", "ROLE_ADMIN");
    private final RestClient client;
    private final CoreCallMaintenance maintenance;

    /** 停止制御を指定しない既存の利用元は従来どおり Core に接続する。 */
    public CoreAccountClient(URI url, String apiKey) {
        this(url, apiKey, new CoreCallMaintenance("", null));
    }

    /**
     * Core の内部 URL とサービス資格情報を設定し、新規の HTTP 呼び出しを停止できるようにする。
     * @param url Core 内部 API のベース URL。
     * @param apiKey Core が確認するサービス用 API キー。
     * @param maintenance 新規呼び出しだけを一時停止するローカル境界。
     */
    @Autowired
    public CoreAccountClient(@Value("${accountbook.core.url}") URI url,
            @Value("${accountbook.core.api-key}") String apiKey, CoreCallMaintenance maintenance) {
        this.maintenance = maintenance;
        if (apiKey.isBlank()) {
            throw new IllegalArgumentException("Core API key is required");
        }
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(3));
        client = RestClient.builder()
                .baseUrl(url.toString())
                .requestFactory(factory)
                .defaultHeader("X-API-KEY", apiKey)
                .build();
    }

    /** 現行セッションを照合し、失効と Core の障害を異なるエラーとして返す。 */
    public UserPrincipal authenticate(String authorization) {
        try (var admitted = maintenance.admitCore()) {
            SessionIdentity identity = client.get().uri("/internal/v1/auth/session")
                    .header(HttpHeaders.AUTHORIZATION, authorization)
                    .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                    .retrieve().body(SessionIdentity.class);

            // Core の既存 userId 応答は通常ユーザーとして扱い、管理者権限は明示された場合だけ引き継ぐ。
            if (identity == null || identity.userId() == null || identity.userId() <= 0) {
                throw new CoreUnavailable();
            }
            String authority = identity.authority() == null ? "ROLE_USER" : identity.authority();
            if (!AUTHORITIES.contains(authority)) {
                throw new CoreUnavailable();
            }
            return new UserPrincipal(identity.userId(), authority, identity.auditor());

        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value();
            if (status == 401 || status == 403) {
                throw new SessionRejected(status);
            }
            throw new CoreUnavailable();
        } catch (RestClientException e) {
            throw new CoreUnavailable();
        }
    }

    @Override
    public AccountIdentity getById(Long id) {
        AccountIdentity result = lookup("/internal/v1/accountbook/accounts/{id}", id);
        if (result == null || !id.equals(result.id())) {
            throw new CoreUnavailable();
        }
        return result;
    }

    /** ID を重複排除して一括照会する。旧 Core のルート未登録時は従来の単件照会を使う。 */
    @Override
    public Map<Long, AccountIdentity> getByIds(List<Long> userIds) {
        var ids = userIds.stream().distinct().toList();
        var identities = new HashMap<Long, AccountIdentity>();

        // 分割ごとに HTTP 受付を確認し、途中で停止された場合は部分結果を返さない。
        for (int start = 0; start < ids.size(); start += MAX_BATCH_SIZE) {
            var chunk = ids.subList(start, Math.min(ids.size(), start + MAX_BATCH_SIZE));
            findBatch(chunk).forEach((id, identity) -> identities.put(id, identity));
        }
        return Map.copyOf(identities);
    }

    // 旧ルートへの互換フォールバックと、不完全な一括応答を区別する。
    private Map<Long, AccountIdentity> findBatch(List<Long> ids) {
        try (var admitted = maintenance.admitCore()) {
            AccountIdentity[] result = client.get().uri(builder -> builder.path("/internal/v1/accountbook/accounts/0")
                    .queryParam("ids", ids).build()).retrieve().body(AccountIdentity[].class);

            if (result == null || result.length != ids.size()) {
                throw new CoreUnavailable();
            }
            Set<Long> requested = Set.copyOf(ids);
            var identities = new HashMap<Long, AccountIdentity>();
            for (var identity : result) {
                if (identity == null || identity.id() == null || !requested.contains(identity.id())
                        || identity.publicId() == null || identity.username() == null
                        || identities.putIfAbsent(identity.id(), identity) != null) {
                    throw new CoreUnavailable();
                }
            }
            return identities;
        } catch (RestClientResponseException error) {
            int status = error.getStatusCode().value();
            if (status == 404 || status == 405) {
                // 一括応答の受付は閉じているため、旧 Core の各単件 HTTP でも停止状態を確認する。
                var identities = new HashMap<Long, AccountIdentity>();
                ids.forEach(id -> identities.put(id, getById(id)));
                return identities;
            }
            throw new CoreUnavailable();
        } catch (RestClientException error) {
            throw new CoreUnavailable();
        }
    }

    @Override
    public AccountIdentity findByPublicId(String publicId) {
        AccountIdentity result = lookup("/internal/v1/accountbook/accounts/by-public-id/{id}", publicId);
        if (result != null && !publicId.equals(result.publicId())) {
            throw new CoreUnavailable();
        }
        return result;
    }

    @Override
    public boolean isActive(long userId) {
        try (var admitted = maintenance.admitCore()) {
            AccountStatus result = client.get().uri("/internal/v1/accountbook/accounts/{id}/status", userId)
                    .retrieve().body(AccountStatus.class);
            if (result == null || result.userId() == null || result.userId() != userId || result.active() == null) {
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
        try (var admitted = maintenance.admitCore()) {
            AccountIdentity identity = client.get().uri(path, value).retrieve().body(AccountIdentity.class);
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
