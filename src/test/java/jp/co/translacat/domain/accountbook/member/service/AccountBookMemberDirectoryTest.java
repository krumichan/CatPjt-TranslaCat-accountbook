package jp.co.translacat.domain.accountbook.member.service;

import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.common.account.AccountDirectory;
import jp.co.translacat.domain.accountbook.common.account.AccountIdentity;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import jp.co.translacat.domain.accountbook.member.dto.AccountBookMemberResponseDto;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;
import jp.co.translacat.domain.accountbook.member.repository.AccountBookMemberRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AccountBookMemberDirectoryTest {
    /** 帳簿で許可された ID のみ一括送信し、帳簿順に表示する。 */
    @Test
    void returnsMembershipOrderFromOneDirectoryCall() {
        // 準備: 帳簿と Core の列順を意図的に異なるものにする。
        var probe = mock(AccountBookMemberDirectoryQuery.class);
        var directory = mock(AccountDirectory.class);
        var service = new AccountBookMemberService(mock(AccountBookAccessService.class),
                mock(AccountBookMemberRepository.class), directory, mock(AccountBookWriteGuard.class), probe);
        when(probe.load(1L, 3L)).thenReturn(List.of(
                new AccountBookMemberDirectoryQuery.Member(10L, 3L, AccountBookMemberRole.OWNER),
                new AccountBookMemberDirectoryQuery.Member(11L, 8L, AccountBookMemberRole.MEMBER)));
        when(directory.getByIds(List.of(3L, 8L))).thenReturn(Map.of(8L, new AccountIdentity(8L, "TC-8", "Eight"),
                3L, new AccountIdentity(3L, "TC-3", "Three")));

        var result = service.getMembers(1L, 3L);

        assertThat(result).extracting(AccountBookMemberResponseDto::username).containsExactly("Three", "Eight");
        verify(directory).getByIds(List.of(3L, 8L));
        verifyNoMoreInteractions(directory);
    }

    /** 権限拒否時に会員の内部 ID を Core へ送らない。 */
    @Test
    void rejectsInaccessibleBookBeforeAnyDirectoryCall() {
        var access = mock(AccountBookAccessService.class);
        var memberships = mock(AccountBookMemberRepository.class);
        var directory = mock(AccountDirectory.class);
        var probe = new AccountBookMemberDirectoryQuery(access, memberships);
        var service = new AccountBookMemberService(access, memberships, directory,
                mock(AccountBookWriteGuard.class), probe);
        when(access.getAccessibleAccountBook(1L, 3L)).thenThrow(new IllegalArgumentException());

        assertThatThrownBy(() -> service.getMembers(1L, 3L)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(memberships, directory);
    }
}
