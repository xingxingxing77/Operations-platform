package com.dev.mall.portal.service.impl;

import com.dev.mall.mapper.UmsMemberReceiveAddressMapper;
import com.dev.mall.model.UmsMember;
import com.dev.mall.model.UmsMemberReceiveAddress;
import com.dev.mall.model.UmsMemberReceiveAddressExample;
import com.dev.mall.portal.service.UmsMemberReceiveAddressService;
import com.dev.mall.portal.service.UmsMemberService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.CollectionUtils;

import java.util.List;

/**
 * 用户地址管理Service实现类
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
        // 批223：补齐批30 P2 登记的缺口 —— update 会清旧默认而 add 不会 ⇒ 库里可攒出多行 default_status=1；
        // 现网多默认 0 个会员（修前量的），但路径可达 ⇒ 与 update 同语义：新默认落库前先清旧的。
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
     * 批223：清掉该会员现有默认地址（add/update 的**唯一落点**）。
     * ⛔ 两个调用点的判空口径各自保持原样：update 沿用 `==1`（批223 前就这样，没证据说要动），add 用 null 安全比较。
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
     * 批30 N-13：默认地址读取口。按 {@code defaultStatus=1} 筛当前会员的行，
     * 排序固定 id 升序取第一条 —— 不排序的话「取哪一条」由 MySQL 的执行计划决定，
     * 同一份数据两次请求可能回不同地址（历史脏数据可有多行 defaultStatus=1）。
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
