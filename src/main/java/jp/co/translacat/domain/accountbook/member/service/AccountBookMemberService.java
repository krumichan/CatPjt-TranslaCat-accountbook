package jp.co.translacat.domain.accountbook.member.service;

import jp.co.translacat.domain.accountbook.accountbook.entity.AccountBook;
import jp.co.translacat.domain.accountbook.accountbook.service.AccountBookAccessService;
import jp.co.translacat.domain.accountbook.lifecycle.AccountBookWriteGuard;
import jp.co.translacat.domain.accountbook.member.dto.AccountBookMemberInviteRequestDto;
import jp.co.translacat.domain.accountbook.member.dto.AccountBookMemberResponseDto;
import jp.co.translacat.domain.accountbook.member.entity.AccountBookMember;
import jp.co.translacat.domain.accountbook.member.repository.AccountBookMemberRepository;
import jp.co.translacat.domain.accountbook.common.account.AccountIdentity;
import jp.co.translacat.domain.accountbook.common.account.AccountDirectory;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AccountBookMemberService {
    private final AccountBookAccessService accountBookAccessService;
    private final AccountBookMemberRepository accountBookMemberRepository;
    private final AccountDirectory accounts;
    private final AccountBookWriteGuard writeGuard;
    private final AccountBookMemberDirectoryQuery memberDirectoryQuery;

    /** 帳簿の閲覧権限を確認した会員を、帳簿の読み取り完了後に一括照会して元の順に返す。 */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public List<AccountBookMemberResponseDto> getMembers(Long accountBookId, Long userId) {
        var members = memberDirectoryQuery.load(accountBookId, userId);
        var identities = accounts.getByIds(members.stream().map(AccountBookMemberDirectoryQuery.Member::userId)
                .toList());
        return members.stream().map(member -> {
            var identity = identities.get(member.userId());
            return new AccountBookMemberResponseDto(member.id(), member.userId(), identity.publicId(),
                    identity.username(), member.role());
        })
                .toList();
    }

    /**
     * 所有者の公開 ID 指定をもとに、新規会員を追加するか離脱済みの会員を復元して返す。自分自身・存在しない利用者・参加済み会員は拒否する。
     */
    @Transactional
    public AccountBookMemberResponseDto inviteMember(
            Long accountBookId, AccountBookMemberInviteRequestDto request, Long ownerUserId) {
        accountBookAccessService.checkOwnerForAccountLookup(accountBookId, ownerUserId);

        // 権限のないユーザーが公開 ID を検索できないよう、所有者の判定を済ませてから照会する。
        AccountIdentity invitedUser = accounts.findByPublicId(request.publicId());

        if (invitedUser == null) {
            throw new IllegalArgumentException("초대할 사용자를 찾을 수 없습니다.");
        }

        if (invitedUser.id().equals(ownerUserId)) {
            throw new IllegalArgumentException("자기 자신은 초대할 수 없습니다.");
        }

        // 所有者と招待先を昇順で確保し、帳簿をロックした後で権限を再確認する。
        writeGuard.lockWritableAccounts(ownerUserId, invitedUser.id());
        AccountBook accountBook = accountBookAccessService.getOwnerAccountBook(accountBookId, ownerUserId);
        Optional<AccountBookMember> existingMember =
                accountBookMemberRepository.findByAccountBook_IdAndUserId(accountBookId, invitedUser.id());

        // 帳簿とアカウントが確保された後に会員行を再利用する。退会済みなら同じ行を一般会員として戻し、参加中なら拒否する。
        if (existingMember.isPresent()) {
            AccountBookMember member = existingMember.get();

            if (!member.isDeleted()) {
                throw new IllegalArgumentException("이미 가계부 멤버입니다.");
            }

            member.restoreAsMember();

            return AccountBookMemberResponseDto.from(member, invitedUser);
        }

        AccountBookMember member = AccountBookMember.createMember(accountBook, invitedUser.id());

        return AccountBookMemberResponseDto.from(accountBookMemberRepository.save(member), invitedUser);
    }

    /**
     * 対象の一般会員が自分の会員行を論理削除する。所有者または有効な会員行がない場合は失敗する。
     */
    @Transactional
    public boolean leaveAccountBook(Long accountBookId, Long userId) {
        writeGuard.lockWritableAccounts(userId);
        writeGuard.checkBook(accountBookId);
        AccountBookMember member =
                accountBookMemberRepository.findByAccountBook_IdAndUserIdAndDeletedFalse(accountBookId, userId)
                        .filter(accountBookMember -> !accountBookMember.isOwner())
                        .orElseThrow(() -> new IllegalArgumentException("나갈 수 있는 멤버를 찾을 수 없습니다."));

        // 利用者の書き込み可否と帳簿を確認し、所有者でない有効な会員行を取得した後でだけ削除する。
        member.delete();

        return true;
    }

    /**
     * 帳簿の所有者が、別の有効な一般会員を論理削除できる。不在・削除済み・所有者は対象外とする。
     */
    @Transactional
    public boolean removeMember(Long accountBookId, Long targetUserId, Long ownerUserId) {
        accountBookAccessService.getOwnerAccountBook(accountBookId, ownerUserId);

        AccountBookMember member =
                accountBookMemberRepository.findByAccountBook_IdAndUserId(accountBookId, targetUserId)
                        .filter(accountBookMember -> !accountBookMember.isOwner())
                        .filter(accountBookMember -> !accountBookMember.isDeleted())
                        .orElseThrow(() -> new IllegalArgumentException("멤버를 찾을 수 없습니다."));

        // 所有者の権限と対象会員の条件を確かめた後に状態を変える。
        member.delete();

        return true;
    }
}