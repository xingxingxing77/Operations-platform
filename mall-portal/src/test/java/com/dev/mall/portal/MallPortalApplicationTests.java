package com.dev.mall.portal;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.junit4.SpringRunner;

@Tag("integration")
@SpringBootTest(properties = "mall.internal.token=it-trans-placeholder-not-a-secret")
public class MallPortalApplicationTests {

    @Test
    public void contextLoads() {
    }

}
