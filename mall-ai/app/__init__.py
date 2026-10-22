"""mall-ai：商城的 AI 侧车进程（Python + FastAPI）。

这个包刻意不挂进根 `pom.xml` 的 `<modules>`：Java reactor 的构建，以及默认的
`mvn test` 与集成测试都完全不受它的存在影响。
反过来也一样——mall-ai 自己的测试由 pytest 执行，Java 构建通过不代表这一侧通过，
两边的测试要各跑各的。
"""
