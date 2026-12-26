package jp.co.translacat.infrastructure.client.ai.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import jp.co.translacat.domain.currency.entity.Currency;
import jp.co.translacat.domain.currency.repository.CurrencyRepository;
import jp.co.translacat.global.security.UserPrincipal;
import jp.co.translacat.infrastructure.core.CoreAccountClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        "ACCOUNTBOOK_DB_URL=jdbc:h2:mem:ai_detached_ledger;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "ACCOUNTBOOK_DB_USERNAME=sa",
        "ACCOUNTBOOK_DB_PASSWORD=",
        "ACCOUNTBOOK_CORE_URL=http://127.0.0.1:1",
        "ACCOUNTBOOK_CORE_API_KEY=synthetic-core",
        "ACCOUNTBOOK_FX_URL=http://127.0.0.1:1",
        "ACCOUNTBOOK_WRITE_ENABLED=true",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@AutoConfigureMockMvc
class AccountBookWithoutAiTest {
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CurrencyRepository currencies;
    @Autowired private ObjectMapper mapper;
    @MockitoBean private CoreAccountClient core;

    /** AI の設定が一切ない起動でも、認証済みの帳簿と明細を保存できる。 */
    @Test
    void bootsAndPersistsLedgerWhileReceiptPreflightKeepsItsErrorContract() throws Exception {
        // Hibernate 管理外の削除フェンスを合成 DB に作る。実際の権限フィルターとガードを通す。
        jdbc.execute("CREATE TABLE account_book_identity_guard (user_id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE account_book_deletion_operation (user_id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE account_book_closure (account_book_id BIGINT PRIMARY KEY)");
        currencies.saveAndFlush(Currency.create("JPY", "Japanese Yen", "¥", 0, true));
        String token = "Bearer synthetic-account";
        when(core.authenticate(token)).thenReturn(new UserPrincipal(92L, "ROLE_USER", "offline-fixture"));

        // AI 未構成でも公開ヘルスが上がり、既存の匿名拒否と帳簿作成が動く。
        mvc.perform(get("/actuator/health").servletPath("/actuator/health"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
        mvc.perform(get("/api/v1/account-books")).andExpect(status().isUnauthorized());
        var created = mvc.perform(post("/api/v1/account-books").header(HttpHeaders.AUTHORIZATION, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"Offline ledger","category":"Private","currencyCode":"JPY"}
                                """))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.body.myRole").value("OWNER"))
                .andReturn().getResponse().getContentAsByteArray();
        long book = mapper.readTree(created).path("body").path("id").asLong();
        assertThat(book).isPositive();

        // OCR の設定欠落はその API の 400 に閉じ、後続の通常明細を妨げない。
        String ledger = "/api/v1/account-books/" + book;
        mvc.perform(get(ledger + "/transactions/receipt-runtime-preflight")
                        .header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isBadRequest());
        mvc.perform(post(ledger + "/transactions/register").header(HttpHeaders.AUTHORIZATION, token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"type":"EXPENSE","title":"Manual entry","category":"Food",
                                 "amount":1230,"transactionDate":"2026-12-26"}
                                """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.body.title").value("Manual entry"));
        mvc.perform(get(ledger).header(HttpHeaders.AUTHORIZATION, token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.body.name").value("Offline ledger"));
        assertThat(jdbc.queryForObject(
                "SELECT COUNT(*) FROM account_book_transactions WHERE account_book_id=?", Long.class, book))
                .isEqualTo(1L);
    }
}
