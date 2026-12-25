package com.dev.mall.portal.member.service.impl;

import com.dev.mall.mapper.UmsMemberReceiveAddressMapper;
import com.dev.mall.model.UmsMember;
import com.dev.mall.model.UmsMemberReceiveAddress;
import com.dev.mall.model.UmsMemberReceiveAddressExample;
import com.dev.mall.portal.member.service.UmsMemberReceiveAddressService;
import com.dev.mall.portal.member.service.UmsMemberService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.util.List;

/**
 * 用户收货地址管理 Service 实现。所有读写都限定在当前登录会员自己的地址行上。
 */
@Service
public class UmsMemberReceiveAddressServiceImpl implements UmsMemberReceiveAddressService {
    @Autowired
    private UmsMemberService memberService;
    @Autowired
    private UmsMemberReceiveAddressMapper addressMapper;
    @Override
    public int add(UmsMemberReceiveAddress address) {
        UmsMember currentMember = memberService.getCurrentMember();
        address.setMemberId(currentMember.getId());
        // update 设新默认前会清旧默认而 add 原本不会，库里可能攒出多行 default_status=1 的记录；
        // 与 update 保持同语义：新默认落库前先清掉旧的。
        if (Integer.valueOf(1).equals(address.getDefaultStatus())) {
            clearOldDefault(currentMember.getId());
        }
        return addressMapper.insert(address);
    }

    @Override
    public int delete(Long id) {
        UmsMember currentMember = memberService.getCurrentMember();
        UmsMemberReceiveAddressExample example = new UmsMemberReceiveAddressExample();
        example.createCriteria().andMemberIdEqualTo(currentMember.getId()).andIdEqualTo(id);
        return addressMapper.deleteByExample(example);
    }

    @Override
    public int update(Long id, UmsMemberReceiveAddress address) {
        address.setId(null);
        UmsMember currentMember = memberService.getCurrentMember();
        UmsMemberReceiveAddressExample example = new UmsMemberReceiveAddressExample();
        example.createCriteria().andMemberIdEqualTo(currentMember.getId()).andIdEqualTo(id);
        if(address.getDefaultStatus()==1){
            //先将原来的默认地址去除
            clearOldDefault(currentMember.getId());
        }
        return addressMapper.updateByExampleSelective(address,example);
    }

    /**
     * 清掉该会员现有的默认地址，是 add/update 两处清除旧默认的唯一实现。
     * 两个调用点的判空写法各自保持原样：update 用 {@code ==1}，add 用 null 安全比较。
     */
    private void clearOldDefault(Long memberId) {
        UmsMemberReceiveAddress record = new UmsMemberReceiveAddress();
        record.setDefaultStatus(0);
        UmsMemberReceiveAddressExample updateExample = new UmsMemberReceiveAddressExample();
        updateExample.createCriteria()
                .andMemberIdEqualTo(memberId)
                .andDefaultStatusEqualTo(1);
        addressMapper.updateByExampleSelective(record, updateExample);
    }

    @Override
    public List<UmsMemberReceiveAddress> list() {
        UmsMember currentMember = memberService.getCurrentMember();
        UmsMemberReceiveAddressExample example = new UmsMemberReceiveAddressExample();
        example.createCriteria().andMemberIdEqualTo(currentMember.getId());
        return addressMapper.selectByExample(example);
    }

    @Override
    public UmsMemberReceiveAddress getItem(Long id) {
        UmsMember currentMember = memberService.getCurrentMember();
        UmsMemberReceiveAddressExample example = new UmsMemberReceiveAddressExample();
        example.createCriteria().andMemberIdEqualTo(currentMember.getId()).andIdEqualTo(id);
        List<UmsMemberReceiveAddress> addressList = addressMapper.selectByExample(example);
        if(!CollectionUtils.isEmpty(addressList)){
            return addressList.get(0);
        }
        return null;
    }

    /**
     * 默认地址读取口。按 {@code defaultStatus=1} 筛当前会员的行，按 id 升序取第一条：
     * 不固定排序的话"取哪一条"由 MySQL 的执行计划决定，同一份数据两次请求可能返回不同地址
     * （历史脏数据可能有多行 defaultStatus=1）。
     */
    @Override
    public UmsMemberReceiveAddress getDefault() {
        UmsMember currentMember = memberService.getCurrentMember();
        UmsMemberReceiveAddressExample example = new UmsMemberReceiveAddressExample();
        example.createCriteria().andMemberIdEqualTo(currentMember.getId()).andDefaultStatusEqualTo(1);
        example.setOrderByClause("id ASC");
        List<UmsMemberReceiveAddress> addressList = addressMapper.selectByExample(example);
        if (!CollectionUtils.isEmpty(addressList)) {
            return addressList.get(0);
        }
        return null;
    }
}
