package jp.co.translacat.global.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import jp.co.translacat.global.dto.ErrorDto;
import jp.co.translacat.global.dto.ResponseDto;
import java.time.LocalDateTime;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import jp.co.translacat.infrastructure.core.CoreAccountClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

/** Core が検証した Bearer セッションに基づいてガケイボのリクエストを許可する。 */
@Configuration
public class AccountBookSecurity {
    private static final String DELETION_PATH = "/internal/v1/accountbook/account-deletions";
    private static final Set<String> READ_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    /**
     * 製品 API に Core のセッション確認と書き込み制御を適用するステートレスなフィルターを登録する。
     * ヘルスチェックは公開し、内部削除パスでは専用 Controller が送信元を照合する。管理 API には管理者権限を要求する。
     */
    @Bean
    SecurityFilterChain accountBookSecurityFilterChain(HttpSecurity http, CoreAccountClient core, ObjectMapper mapper, AccountBookWriteGuard guard,
            @Value("${accountbook.write-enabled:false}") boolean writeEnabled) throws Exception {
        // サーバー側セッションを作らず、コントローラーに入る前にアカウントと書き込み可否を検査する。
        return http
                .csrf(csrf -> csrf.disable())
                .requestCache(cache -> cache.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new SessionFilter(core, mapper, guard, writeEnabled), AnonymousAuthenticationFilter.class)
                .exceptionHandling(errors -> errors.accessDeniedHandler((request, response, error) ->
                        failure(mapper, request, response, 403, "ACCESS_DENIED", "권한이 없습니다.")))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                        .requestMatchers(DELETION_PATH, DELETION_PATH + "/**").permitAll()
                        .requestMatchers("/api/v1/admin/**").hasAuthority("ROLE_ADMIN")
                        .anyRequest().authenticated())
                .build();
    }

    private static final class SessionFilter extends OncePerRequestFilter {
        private final CoreAccountClient core;
        private final ObjectMapper mapper;
        private final AccountBookWriteGuard guard;
        private final boolean writeEnabled;

        private SessionFilter(CoreAccountClient core, ObjectMapper mapper, AccountBookWriteGuard guard, boolean writeEnabled) {
            this.core = core;
            this.mapper = mapper;
            this.guard = guard;
            this.writeEnabled = writeEnabled;
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            String path = request.getServletPath();
            return path.equals("/actuator/health") || path.startsWith("/actuator/health/")
                    || path.equals(DELETION_PATH) || path.startsWith(DELETION_PATH + "/");
        }

        /**
         * Core の認証結果と帳簿側の削除・書き込み制限を通過した要求を次の処理へ渡す。
         * 拒否時は状態と公開エラーを返す。処理を委譲した場合、終了時は例外があってもセキュリティコンテキストを消去する。
         */
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            // ログアウトや失効を Core と同じ時点で判定するため、JWT のローカル複製は持たない。
            String authorization = request.getHeader("Authorization");
            if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() <= 7) {
                failure(mapper, request, response, 401, "UNAUTHORIZED", "로그인이 필요합니다.");
                return;
            }

            UserPrincipal principal;
            try {
                principal = core.authenticate(authorization);
            } catch (CoreAccountClient.SessionRejected error) {
                failure(mapper, request, response, error.status(), "UNAUTHORIZED", "로그인이 필요합니다.");
                return;
            } catch (CoreAccountClient.CoreUnavailable error) {
                failure(mapper, request, response, 503, "ACCOUNT_SERVICE_UNAVAILABLE", "계정 서비스를 사용할 수 없습니다.");
                return;
            }

            // 先に発行された有効な Bearer が届いても、永続化済みの削除フェンスを優先する。
            if (guard.isBlocked(principal.id())) {
                failure(mapper, request, response, 409, "ACCOUNT_BOOK_ACCOUNT_DELETING",
                        "계정 삭제가 진행 중입니다.");
                return;
            }

            // 読み取り比較中は旧 writer が唯一の書き込み担当である。
            if (!writeEnabled && !isReadRequest(request)) {
                failure(mapper, request, response, 503, "ACCOUNT_BOOK_READ_ONLY", "가계부에 쓸 수 없습니다.");
                return;
            }

            // 全ての拒否条件を通過した場合だけ、この要求の間だけ有効な認証情報を作る。
            var context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    principal, null, List.of(new SimpleGrantedAuthority(principal.authority()))));
            SecurityContextHolder.setContext(context);
            try {
                chain.doFilter(request, response);
            } finally {
                SecurityContextHolder.clearContext();
            }
        }

        // 取引一覧の既存 API は検索条件を POST ボディで受け取る。
        private static boolean isReadRequest(HttpServletRequest request) {
            return READ_METHODS.contains(request.getMethod())
                    || (request.getMethod().equals("POST")
                            && request.getServletPath().matches("/api/v1/account-books/[0-9]+/transactions"));
        }
    }

    // 既存の API レスポンス型を維持し、依存側の認証情報を含めない。
    // HTTP 状態と公開エラー情報を指定エンコーディングの JSON 応答に書く。書き込み失敗は呼び出し側へ伝える。
    private static void failure(ObjectMapper mapper, HttpServletRequest request, HttpServletResponse response,
            int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");

        // HTTP メタデータを確定してから、製品 API 共通のエラー構造をシリアライズする。
        var body = ErrorDto.builder().errorCode(code).path(request.getRequestURI()).build();
        var envelope = ResponseDto.<ErrorDto>builder().resultCode(status).message(message)
                .body(body).createDate(LocalDateTime.now()).build();
        mapper.writeValue(response.getWriter(), envelope);
    }
}