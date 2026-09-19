# mall-swarm 从零搭建指南（IDEA 实操版）

> 目标：在 IntelliJ IDEA 里从 0 复现 `E:\java-agent\mall-swarm` 的完整流程——建父工程、建模块、配中间件、按序启动。
> 项目技术栈：Spring Boot 3.5.14 + Spring Cloud 2025.0.2 + Spring Cloud Alibaba 2025.0.0.0 + Sa-Token 1.42.0 +
> MyBatis，JDK 17。

---

## 第 0 步：准备环境

| 项     | 要求                             | 说明                                                                                      |
|--------|----------------------------------|-------------------------------------------------------------------------------------------|
| JDK    | **17**                           | 项目 `java.version=17`；IDEA 中 File → Project Structure → SDK 选 17                      |
| Maven  | 3.6+                             | IDEA 自带即可；`settings.xml` 建议配阿里云镜像（原项目 pom 内也内置了 aliyun repository） |
| IDEA   | Ultimate                         | 需要 Spring Boot / Spring Cloud 支持；Community 可用但无 yml 提示                         |
| Docker | Docker Desktop                   | 跑 MySQL、Nacos 等中间件                                                                  |
| 插件   | Lombok（内置）、MyBatisX（可选） |                                                                                           |

---

## 第 1 步：用 Docker 起基础设施

项目根目录的 `docker-compose.yml` 已定义好全部中间件：

```bash
cd E:/java-agent/mall-swarm
docker-compose up -d mysql redis nacos elasticsearch rabbitmq minio mongo
```

| 服务          | 版本              | 端口       | 用途                                              |
|---------------|-------------------|------------|---------------------------------------------------|
| MySQL         | 8.0               | 3306       | 主库，需导入 `document/sql/mall.sql` 建 `mall` 库 |
| Nacos         | v3.0.3            | 8848       | 注册中心 + 配置中心                               |
| Redis         | 7                 | 6379       | 缓存 / Sa-Token 会话                              |
| Elasticsearch | 8.12.0            | 9200       | mall-search 商品搜索                              |
| RabbitMQ      | 3.9.11-management | 5672/15672 | 消息（portal/search 用）                          |
| MinIO         | RELEASE.2025-03   | 9000       | 文件上传（本地替代阿里云 OSS）                    |
| MongoDB       | 4                 | 27017      | portal 部分业务                                   |

注意：

- ES 用的是项目自建的 `mall-es-ik:8.12.0` 镜像（带 IK 中文分词器），构建说明见 `document/docker`
  目录；第一次跑本地没有该镜像时，先按说明构建，或临时换官方 `elasticsearch:8.12.0`（只是没有中文分词）。
- 导入数据库：`mysql -uroot -proot < document/sql/mall.sql`（或用 Navicat/DataGrip 导入）。

---

## 第 2 步：在 IDEA 里建父工程（聚合 POM）

1. File → New Project → **Empty Project**（不要用 Spring Initializr，它建不出多模块结构），位置如
   `E:\java-agent\my-mall-swarm`。
2. 在根目录手工创建 `pom.xml`，关键内容：
    - `<packaging>pom</packaging>` —— 聚合工程的标志；
    - `<parent>` 继承 `org.springframework.boot:spring-boot-starter-parent:3.5.14`；
    - `<properties>` 集中声明所有版本号：

      ```xml
      <spring-cloud.version>2025.0.2</spring-cloud.version>
      <spring-cloud-alibaba.version>2025.0.0.0</spring-cloud-alibaba.version>
      <sa-token.version>1.42.0</sa-token.version>
      <mybatis-spring-boot-starter.version>3.0.4</mybatis-spring-boot-starter.version>
      <druid.version>1.2.24</druid.version>
      <knife4j.version>4.5.0</knife4j.version>
      <pagehelper-starter.version>2.1.1</pagehelper-starter.version>
      <hutool.version>5.8.40</hutool.version>
      <!-- 等等，全清单见原项目 pom.xml 31-61 行 -->
      ```

    - `<dependencyManagement>` 里 **import 两个 BOM**（spring-cloud-dependencies、spring-cloud-alibaba-dependencies，均
      `type=pom` + `scope=import`），并把所有第三方依赖版本收敛到此处；
    - `<dependencies>` 放全局公共依赖：actuator、aop、test、hutool-all、lombok、configuration-processor；
    - `<build>` 里配 `maven-compiler-plugin` 的 `-parameters` 编译参数（解决 Spring Boot 3.2+ 参数名保留问题）；
    - `<modules>` 先留空，后面每建一个模块加一行。
3. 右键 pom.xml → **Add as Maven Project**，让 IDEA 识别为 Maven 工程；Settings → Build Tools → Maven 确认 settings.xml
   路径正确。

> **建议**：不用手敲 pom，直接把原项目 `pom.xml` 拷过来当模板，逐行读懂 dependencyManagement 里每个条目的用途。这类大工程手写坐标极易出错。

---

## 第 3 步：按依赖顺序建模块

`<modules>` 的顺序就是依赖顺序，不能乱：

```xml
<modules>
    <module>mall-common</module>   <!-- ① 纯工具库 -->
    <module>mall-mbg</module>      <!-- ② 代码生成 -->
    <module>mall-demo</module>     <!-- ⑥ 可先跳过 -->
    <module>mall-admin</module>    <!-- ⑤ 后台业务 -->
    <module>mall-search</module>   <!-- ⑦ 按需 -->
    <module>mall-portal</module>   <!-- ⑦ 按需 -->
    <module>mall-monitor</module>  <!-- ③ 监控中心 -->
    <module>mall-gateway</module>  <!-- ④ 网关 -->
    <module>mall-auth</module>     <!-- ④ 认证中心 -->
</modules>
```

### ① mall-common（纯 jar 工具模块，最先建）

- 右键父工程 → New → Module → Maven，`artifactId=mall-common`；
- **不要**加 `spring-boot-maven-plugin`（它是被依赖的库，不打可执行 jar）；
- 内容：统一返回结果 `CommonResult`、分页封装 `CommonPage`、Redis 配置、全局异常处理、日志/logback 配置等；
- 建完在父 pom `<modules>` 加一行，根目录 `mvn install`，供后续模块引用。

### ② mall-mbg（MyBatis Generator 代码生成模块）

- 依赖 mall-common；不写业务代码，配置 `generator.properties` + `generatorConfig.xml` 连上第 1 步的 `mall` 库；
- 运行生成：`mvn mybatis-generator:generate` 或跑其 `MyBatisGeneratorRun` 主类，生成 model / mapper / xml；
- 这是整个项目「代码生成」环节最有学习价值的一步。

### ③ mall-monitor（监控中心，端口 8101）

- 独立服务、依赖最少，适合第一个练手的 Boot 服务；
- `spring-boot-admin-starter-server` + nacos discovery。

### ④ mall-auth（认证中心，8401）/ mall-gateway（网关，8201）

- auth：Sa-Token 授权服务，登录颁发 token，依赖 Redis + Nacos；
- gateway：Spring Cloud Gateway（ **WebFlux，不能引 `spring-boot-starter-web`**），集成 sa-token-reactor
  做统一鉴权、knife4j-gateway 聚合各服务 API 文档、路由转发到后端服务。

### ⑤ mall-admin（后台业务服务，8080）

- 最大的业务模块：依赖 mall-common + mall-mbg；
- 全套配置：MySQL/Druid 数据源、Redis、MinIO、springdoc（swagger-ui）、Sa-Token、logstash 日志。

### ⑥⑦ mall-demo（8082）、mall-search（8081）、mall-portal（8085）

- demo：远程调用测试服务，可先跳过；
- search：依赖 Elasticsearch；
- portal：依赖 RabbitMQ、MongoDB。

### 每个 Boot 服务模块的通用做法

- New → Module → Maven，写启动类（`@SpringBootApplication`）+ `application.yml` + `application-dev.yml`；
- pom 里加 `spring-boot-maven-plugin`；打镜像时按需声明 `docker-maven-plugin`（父 pom pluginManagement 已配好，子模块只写
  `<plugin>` 声明即可）；
- yml 从原项目对照着写：数据源、Redis、nacos `server-addr` 都是 `localhost`。

---

## 第 4 步：配置 Nacos 配置中心

> 这是从零走流程 **最容易卡住**的环节。

项目采用「本地 yml 只写 `spring.config.import`」模式（见 `mall-admin/src/main/resources/application-dev.yml`）：

```yaml
spring:
  cloud:
    nacos:
      discovery:
        server-addr: localhost:8848
      config:
        server-addr: localhost:8848
        file-extension: yaml
  config:
    import:
      - nacos:mall-admin-dev.yaml?refreshEnabled=true
```

所以服务启动前必须先把配置发布进 Nacos：

1. 打开 http://localhost:8848/nacos ；
2. 新建 namespace（原仓库未配 namespace，用 public 即可）；
3. 把仓库 `config/` 目录下的 yaml 逐个发布为配置， **dataId 必须完全一致**：

   | 文件 | dataId |
      |---|---|
   | `config/admin/mall-admin-dev.yaml` | `mall-admin-dev.yaml` |
   | `config/gateway/mall-gateway-dev.yaml` | `mall-gateway-dev.yaml` |
   | `config/portal/mall-portal-dev.yaml` | `mall-portal-dev.yaml` |
   | `config/search/mall-search-dev.yaml` | `mall-search-dev.yaml` |
   | `config/demo/mall-demo-dev.yaml` | `mall-demo-dev.yaml` |

4. dataId 对不上（比如少了 `-dev` 后缀），启动会直接报找不到配置。

---

## 第 5 步：按顺序启动、验证

在 IDEA 里给每个服务建 Spring Boot Run Configuration，按此顺序启动：

```
Nacos（docker 里已在跑）
→ mall-auth   (8401)
→ mall-admin  (8080)
→ mall-gateway(8201)
→ mall-monitor(8101)   # 可选
→ mall-search / mall-portal   # 按需
```

**端口总表**：

| 服务         | 端口 | 服务        | 端口 |
|--------------|------|-------------|------|
| mall-gateway | 8201 | mall-search | 8081 |
| mall-auth    | 8401 | mall-demo   | 8082 |
| mall-monitor | 8101 | mall-portal | 8085 |
| mall-admin   | 8080 | Nacos       | 8848 |

**验证点**：

- [ ] Nacos 服务列表能看到注册上来的服务；
- [ ] 网关文档 http://localhost:8201/doc.html （knife4j 聚合）可打开；
- [ ] 走通完整链路：网关 → Sa-Token 鉴权 → auth 颁发 token → admin 业务 → MySQL/Redis。

---

## 推荐学习路径

不要 9 个模块一次全建。建议顺序：

```
父 pom → mall-common → mall-mbg（跑一次代码生成）
→ mall-monitor（最简单的 Boot 服务，熟悉 nacos 注册）
→ mall-auth + mall-gateway + mall-admin（微服务核心链路）
→ 其余按需
```

- 前端 mall-admin-web 想联调再 clone（https://github.com/macrozheng/mall-admin-web ），不在本次范围；
- 原项目 `mall-common`、`mall-mbg` 的源码结构是现成的「标准答案」，建模块时对照其目录（`src/main/java/com/macro/mall/...`）和
  yml 抄写理解，比凭记忆从零写高效得多；
- 仓库 `document/` 目录下还有 pdm（数据库设计）、docker、k8s、ELK 资料，走到对应阶段再看。

---

## 附：mall-common 起步骨架示例

新建 `mall-common/pom.xml`：

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>
    <parent>
        <groupId>com.macro.mall</groupId>
        <artifactId>mall-swarm</artifactId>
        <version>1.0-SNAPSHOT</version>
    </parent>
    <artifactId>mall-common</artifactId>
    <packaging>jar</packaging>

    <dependencies>
        <dependency>
            <groupId>com.github.pagehelper</groupId>
            <artifactId>pagehelper</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-web</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-data-redis</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.data</groupId>
            <artifactId>spring-data-commons</artifactId>
        </dependency>
        <dependency>
            <groupId>com.github.xiaoymin</groupId>
            <artifactId>knife4j-openapi3-jakarta-spring-boot-starter</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springdoc</groupId>
            <artifactId>springdoc-openapi-starter-webmvc-ui</artifactId>
        </dependency>
        <dependency>
            <groupId>net.logstash.logback</groupId>
            <artifactId>logstash-logback-encoder</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-validation</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.cloud</groupId>
            <artifactId>spring-cloud-starter-loadbalancer</artifactId>
        </dependency>
    </dependencies>
</project>
```

> 依赖版本全部由父 pom 的 `dependencyManagement` 统一管理，子模块不写 `<version>`。

首批三个类（对照原项目补全实现）：

- `com.macro.mall.common.api.CommonResult<T>` —— 统一响应体；
- `com.macro.mall.common.api.CommonPage<T>` —— PageHelper 分页封装；
- `com.macro.mall.common.exception.GlobalExceptionHandler` —— `@RestControllerAdvice` 全局异常。

建好后在父 pom `<modules>` 追加 `<module>mall-common</module>`，根目录执行 `mvn clean install -DskipTests`，即完成第一个模块的落地。
