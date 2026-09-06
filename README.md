# stock-analysis-trading · 量化交易智能工作台

基于 COLA 分层架构（JDK 25 + Spring Boot 4.1）的量化交易工作台。
集成三个开源上游：[tick-stock-panel](https://github.com/shy3130/tick-stock-panel)（骨架级参考）、
[Vibe-Trading](https://github.com/HKUDS/Vibe-Trading)、[daily_stock_analysis](https://github.com/ZhuLinsen/daily_stock_analysis)，
框架层采用 [COLA](https://github.com/alibaba/COLA)（spring-boot-4 分支）与
[AgentScope Java](https://github.com/agentscope-ai/agentscope-java)。

完整设计方案见 [docs/INTEGRATION-PLAN.md](docs/INTEGRATION-PLAN.md)。

## 目录结构（frontend / backend 分包，对齐 tick-stock-panel 惯例）

```
├── backend/                          # Java 后端（COLA 六模块 Maven 多模块）
│   ├── pom.xml                       # parent：依赖管理（COLA 6.x BOM + SB 4.1.1）
│   ├── stock-analysis-trading-client/          # 对外契约：ServiceI + Cmd/Qry/DTO
│   ├── stock-analysis-trading-adapter/         # 适配器：REST/SSE（web.tsp 兼容 + web.workbench 原生）
│   ├── stock-analysis-trading-app/             # 应用层：按业务域分包的用例编排
│   ├── stock-analysis-trading-domain/          # 领域层：纯领域逻辑 + Gateway 接口
│   ├── stock-analysis-trading-infrastructure/  # 基础设施：GatewayImpl / 数据源 / 存储 / 推送
│   └── start/                        # 启动模块（唯一可运行）
├── frontend/                         # 前端工作台（见 frontend/README.md）
├── docs/                             # 设计文档 / 上游 checkpoint / ADR
└── external/                         # 上游 subtree vendor（M0 引入 tick-stock-panel）
```

依赖方向：`start → adapter → app ─┬→ infrastructure → domain → client`。

## 构建

```bash
cd backend
./mvnw compile        # 编译
./mvnw test           # 测试（JDK 25）
./mvnw spring-boot:run -pl start   # 启动
```

要求 JDK 25。若 shell 默认 JAVA_HOME 版本较低：
`JAVA_HOME="<jdk-25 路径>" ./mvnw ...`
