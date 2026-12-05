package jp.co.translacat.domain.accountbook.member.dto;

import jp.co.translacat.domain.accountbook.common.account.AccountIdentity;
import jp.co.translacat.domain.accountbook.member.entity.AccountBookMember;
import jp.co.translacat.domain.accountbook.member.enums.AccountBookMemberRole;

public record AccountBookMemberResponseDto(
        Long id, Long userId, String publicId, String username, AccountBookMemberRole role) {
    public static AccountBookMemberResponseDto from(AccountBookMember member, AccountIdentity account) {
        return new AccountBookMemberResponseDto(member.getId(), member.getUserId(),
                account.publicId(), account.username(), member.getRole());
    }
}
