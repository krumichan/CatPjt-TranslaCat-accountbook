package jp.co.translacat.domain.accountbook.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** レプリカ照合の有効化・認可・不正な依頼を、業務 DB なしで確認する。 */
class ReplicaCloseCheckTest {
    private static final String GENERATION = "accountbook-20000101-v1";
    private static final String SEAL = "01".repeat(32);
    private static final String ACCESS_KEY = UUID.randomUUID().toString();

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final AccountBookWriteGuard guard = mock(AccountBookWriteGuard.class);

    /** 無効構成では承認、証明の読出し、期限切れ削除を実行しない。 */
    @Test
    void disabledDoesNotAccessDatabase() {
        var service = new ReplicaCloseCheck(jdbc, guard, "", "", "", "", true);
        UUID operation = UUID.randomUUID();
        UUID ticket = UUID.randomUUID();

        assertThat(service.authorized(ACCESS_KEY)).isFalse();
        assertThat(service.approve(1L, operation, null)).isFalse();
        assertThat(service.receipt(1L, operation, 1L, ticket)).isNull();
        service.retireExpired();

        verifyNoInteractions(jdbc, guard);
    }

    /** 同じ照合設定を読み込んでも、書込み主体だけが専用の経路を認可する。 */
    @Test
    void directionKeyOnlyAuthorizesWriter() throws GeneralSecurityException {
        String signer = signingKey();
        var writer = new ReplicaCloseCheck(jdbc, guard, GENERATION, SEAL, ACCESS_KEY, signer, true);
        var preview = new ReplicaCloseCheck(jdbc, guard, GENERATION, SEAL, ACCESS_KEY, signer, false);

        assertThat(writer.authorized(ACCESS_KEY)).isTrue();
        assertThat(writer.authorized(SEAL)).isFalse();
        assertThat(writer.authorized(ACCESS_KEY + " ")).isFalse();
        assertThat(preview.authorized(ACCESS_KEY)).isFalse();

        verifyNoInteractions(jdbc, guard);
    }

    /** 設定が部分的、または照合用と認可用の鍵が同じならサービスの構成を拒否する。 */
    @Test
    void partialOrReusedKeyConfigurationIsRejected() throws GeneralSecurityException {
        String signer = signingKey();

        assertThatIllegalArgumentException()
                .isThrownBy(() -> new ReplicaCloseCheck(jdbc, guard, GENERATION, "", "", "", true));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new ReplicaCloseCheck(jdbc, guard, GENERATION, SEAL, SEAL, signer, true));

        verifyNoInteractions(jdbc, guard);
    }

    /** 別世代、期限の精度違反、非正規タグは本人のロックを取る前に拒否する。 */
    @Test
    void malformedApprovalIsRejectedBeforeLockingOwner() throws GeneralSecurityException {
        var service = new ReplicaCloseCheck(jdbc, guard, GENERATION, SEAL, ACCESS_KEY, signingKey(), true);
        UUID operation = UUID.randomUUID();
        UUID ticket = UUID.randomUUID();
        Instant requested = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant expires = requested.plusSeconds(60L);
        String version = "replica-close-v1";
        String validTag = "ab".repeat(32);
        var wrongGeneration = new ReplicaCloseCheck.Approval(
                version, "accountbook-20000101-v2", 1L, ticket, requested, expires, validTag);
        var tooPrecise = new ReplicaCloseCheck.Approval(
                version, GENERATION, 1L, ticket, requested, expires.plusNanos(1L), validTag);
        var wrongTag = new ReplicaCloseCheck.Approval(
                version, GENERATION, 1L, ticket, requested, expires, "AB".repeat(32));

        assertThat(service.approve(1L, operation, wrongGeneration)).isFalse();
        assertThat(service.approve(1L, operation, tooPrecise)).isFalse();
        assertThat(service.approve(1L, operation, wrongTag)).isFalse();

        verifyNoInteractions(jdbc, guard);
    }

    // 製品で使う形式の鍵を各試験で生成し、固定の秘密鍵をテスト資源に持ち込まない。
    private static String signingKey() throws GeneralSecurityException {
        var generator = KeyPairGenerator.getInstance("Ed25519");
        return Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded());
    }
}
