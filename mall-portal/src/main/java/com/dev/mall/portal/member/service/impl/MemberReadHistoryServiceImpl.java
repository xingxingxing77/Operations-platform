package com.dev.mall.portal.member.service.impl;

import com.dev.mall.model.UmsMember;
import com.dev.mall.portal.member.domain.MemberReadHistory;
import com.dev.mall.portal.member.repository.MemberReadHistoryRepository;
import com.dev.mall.portal.member.service.MemberReadHistoryService;
import com.dev.mall.portal.member.service.UmsMemberService;
import com.mongodb.client.result.DeleteResult;
import org.bson.types.ObjectId;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * 会员浏览记录管理Service实现类
 */
@Service
public class MemberReadHistoryServiceImpl implements MemberReadHistoryService {
    @Autowired
    private MemberReadHistoryRepository memberReadHistoryRepository;
    @Autowired
    private UmsMemberService memberService;
    @Autowired
    private MongoTemplate mongoTemplate;
    @Override
    public int create(MemberReadHistory memberReadHistory) {
        UmsMember member = memberService.getCurrentMember();
        memberReadHistory.setMemberId(member.getId());
        memberReadHistory.setMemberNickname(member.getNickname());
        memberReadHistory.setMemberIcon(member.getIcon());
        memberReadHistory.setId(null);
        memberReadHistory.setCreateTime(new Date());
        memberReadHistoryRepository.save(memberReadHistory);
        return 1;
    }

    @Override
    public int delete(List<String> ids) {
        if (CollectionUtils.isEmpty(ids)) {
            return 0;
        }
        UmsMember member = memberService.getCurrentMember();
        //库里的 _id 是 ObjectId，非法/非 ObjectId 形状的 id 直接忽略
        List<ObjectId> objectIds = new ArrayList<>();
        for (String id : ids) {
            if (ObjectId.isValid(id)) {
                objectIds.add(new ObjectId(id));
            }
        }
        if (objectIds.isEmpty()) {
            return 0;
        }
        //必须同时限定 memberId，否则任何会员拿到别人的记录 id 就能删他人浏览记录。
        //这里用「集合名」重载而不是实体重载：带实体会按 @Id 的 String 类型转换条件值，ObjectId 反而匹配不上
        Query query = Query.query(Criteria.where("_id").in(objectIds).and("memberId").is(member.getId()));
        DeleteResult result = mongoTemplate.remove(query, mongoTemplate.getCollectionName(MemberReadHistory.class));
        return (int) result.getDeletedCount();
    }

    @Override
    public Page<MemberReadHistory> list(Integer pageNum, Integer pageSize) {
        UmsMember member = memberService.getCurrentMember();
        Pageable pageable = PageRequest.of(pageNum-1, pageSize);
        return memberReadHistoryRepository.findByMemberIdOrderByCreateTimeDesc(member.getId(),pageable);
    }

    @Override
    public void clear() {
        UmsMember member = memberService.getCurrentMember();
        memberReadHistoryRepository.deleteAllByMemberId(member.getId());
    }
}
