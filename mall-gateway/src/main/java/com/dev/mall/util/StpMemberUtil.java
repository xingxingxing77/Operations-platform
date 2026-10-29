/*
 * Copyright 2020-2099 sa-token.cc
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dev.mall.util;

import cn.dev33.satoken.jwt.StpLogicJwtForSimple;
import cn.dev33.satoken.stp.StpLogic;

/**
 * @description 前台商城用户登录认证工具类
 * 拷贝于默认的StpUtil，仅改动了TYPE
 * @date 2024/1/26
 */
public class StpMemberUtil {

	private StpMemberUtil() {}
	
	/**
	 * 多账号体系下的类型标识
	 */
	public static final String TYPE = "memberLogin";
	
	/**
	 * 底层使用的 StpLogic 对象
	 */
	public static StpLogic stpLogic = new StpLogicJwtForSimple(TYPE);

	
	
	// --- 注销 

	// 会话查询

	/**
	 * 检验当前会话是否已经登录，如未登录，则抛出异常
	 */
 	public static void checkLogin() {
 		stpLogic.checkLogin();
 	}

 	
 	
	// ------------------- 二级认证 -------------------  

}
