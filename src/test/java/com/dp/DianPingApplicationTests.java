package com.dp;

import com.dp.service.impl.ShopServiceImpl;
import com.dp.utils.RedisIdWorker;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

import javax.annotation.Resource;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import com.dp.entity.Shop;
import com.dp.utils.RedisConstants;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@SpringBootTest
class DianPingApplicationTests {

    @Resource
    private ShopServiceImpl shopService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;


    @Resource
    private RedisIdWorker redisIdWorker;

    /** 500 个线程的线程池，全局复用 */
    private final ExecutorService es = Executors.newFixedThreadPool(500);

    @Test
    void testSaveShop() throws InterruptedException {
        shopService.saveShop2Redis(1L, 10L);
    }

    @Test
    void testIdWorker() throws InterruptedException {
        int threadCount = 300;      // 300 个线程
        int perThread = 100;        // 每个线程生成 100 个 → 总共 3 万个

        CountDownLatch latch = new CountDownLatch(threadCount);
        // 线程安全的 Set，用来查重（普通 HashSet 在并发下会出错）
        Set<Long> ids = ConcurrentHashMap.newKeySet();
        AtomicInteger dup = new AtomicInteger(0);

        Runnable task = () -> {
            for (int i = 0; i < perThread; i++) {
                long id = redisIdWorker.nextId("order");
                if (!ids.add(id)) {          // add 返回 false 说明已存在 → 重复了
                    dup.incrementAndGet();
                    System.out.println("重复 ID! " + id);
                }
            }
            latch.countDown();               // 这个线程干完了，计数减 1
        };

        long begin = System.currentTimeMillis();
        for (int i = 0; i < threadCount; i++) {
            es.submit(task);                 // 丢进线程池，异步跑
        }
        latch.await();                       // 主线程在这里等着，直到计数归 0

        long end = System.currentTimeMillis();
        System.out.println("===== 结果 =====");
        System.out.println("生成总数 = " + (threadCount * perThread));
        System.out.println("去重后   = " + ids.size());
        System.out.println("重复数   = " + dup.get());
        System.out.println("耗时     = " + (end - begin) + " ms");
        System.out.println("样例 id  = " + ids.stream().findFirst().orElse(0L));
    }

    @Test
    void loadShopData() {
        // 1.查出所有店铺
        List<Shop> list = shopService.list();

        // 2.按 typeId 分组：{1->[店1,店2...], 2->[...]}
        Map<Long, List<Shop>> map = list.stream()
                .collect(Collectors.groupingBy(Shop::getTypeId));

        // 3.一个类型一个 key，批量写入
        for (Map.Entry<Long, List<Shop>> entry : map.entrySet()) {
            Long typeId = entry.getKey();
            String key = RedisConstants.SHOP_GEO_KEY + typeId;
            List<Shop> shops = entry.getValue();

            // 4.组装成 GeoLocation 列表
            List<RedisGeoCommands.GeoLocation<String>> locations = new ArrayList<>(shops.size());
            for (Shop shop : shops) {
                locations.add(new RedisGeoCommands.GeoLocation<>(
                        shop.getId().toString(),                 // member = 店铺id
                        new Point(shop.getX(), shop.getY())      // Point(经度, 纬度)
                ));
            }
            // 5.一次性写入，比循环单个 add 快
            stringRedisTemplate.opsForGeo().add(key, locations);
        }
    }

    @Test
    void testHyperLogLog() {
        // 1. 准备一个 1000 长度的数组，攒够一批再发
        String[] values = new String[1000];
        int j = 0;
        for (int i = 0; i < 1000000; i++) {
            j = i % 1000;
            values[j] = "user_" + i;
            // 2. 攒满 1000 条，一次性写进 HLL
            if (j == 999) {
                stringRedisTemplate.opsForHyperLogLog().add("hl2", values);
            }
        }
        // 3. 统计结果
        Long count = stringRedisTemplate.opsForHyperLogLog().size("hl2");
        System.out.println("count = " + count);
    }


}
