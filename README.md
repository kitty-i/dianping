# DianPing

基于 Spring Boot、MyBatis-Plus、Redis 和 MySQL 实现的本地生活点评后端服务，包含用户登录、店铺查询、探店笔记、关注、优惠券秒杀等核心功能。

本仓库是基于黑马程序员点评教程的改版，保留原代码中的作者署名。初始化脚本中的用户账号为合成演示数据。

## 技术栈

- Java 8 / Spring Boot 2.3
- MyBatis-Plus / MySQL
- Redis / Redisson
- Maven

## 本地运行

1. 创建 MySQL 数据库 `dianping`，执行 `src/main/resources/db/dianping.sql`。
2. 启动 Redis，默认连接 `127.0.0.1:6380`。
3. 设置数据库密码环境变量 `DB_PASSWORD`。如连接信息不同，可同时设置 `DB_URL` 和 `DB_USERNAME`。
4. 执行 `mvn spring-boot:run`，服务默认监听 `8081` 端口。

## 主要功能

- 短信验证码登录与登录态刷新
- 店铺缓存、分类和地理位置查询
- 探店笔记发布、点赞与滚动分页
- 用户关注与共同关注
- 优惠券秒杀、分布式锁和异步下单
