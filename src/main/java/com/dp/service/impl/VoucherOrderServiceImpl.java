package com.dp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.dp.dto.Result;
import com.dp.entity.VoucherOrder;
import com.dp.mapper.VoucherOrderMapper;
import com.dp.service.ISeckillVoucherService;
import com.dp.service.IVoucherOrderService;
import com.dp.utils.RedisIdWorker;
import com.dp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder> implements IVoucherOrderService {

    @Resource
    private ISeckillVoucherService seckillVoucherService;

    @Resource
    private RedisIdWorker redisIdWorker;

    @Resource
    private RedissonClient redissonClient;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    /** 秒杀 Lua 脚本 */
    private static final DefaultRedisScript<Long> SECKILL_SCRIPT;

    static {
        SECKILL_SCRIPT = new DefaultRedisScript<>();
        SECKILL_SCRIPT.setLocation(new ClassPathResource("seckill.lua"));
        SECKILL_SCRIPT.setResultType(Long.class);
    }

    private static final String QUEUE_NAME = "stream.orders";
    private static final String GROUP_NAME = "g1";
    /** 生产环境应改成"IP:端口"，多实例才分得清 */
    private static final String CONSUMER_NAME = "c1";
    /** 消费者线程数：同组多消费者并行消费，提升消费吞吐 */
    private static final int CONSUMER_THREADS = 4;
    /** 阻塞读的等待时长：BLOCK 期间会独占共享连接，缩短到 200ms 降低对其他命令的影响 */
    private static final Duration BLOCK_TIMEOUT = Duration.ofMillis(200);

    private static final ExecutorService SECKILL_ORDER_EXECUTOR = Executors.newFixedThreadPool(CONSUMER_THREADS);

    @PostConstruct
    private void init() {
        // 组不存在就创建；已存在会抛异常，忽略即可
        try {
            stringRedisTemplate.opsForStream().createGroup(QUEUE_NAME, GROUP_NAME);
            log.info("创建消费者组 {} 成功", GROUP_NAME);
        } catch (Exception e) {
            log.info("消费者组 {} 已存在", GROUP_NAME);
        }
        for (int i = 0; i < CONSUMER_THREADS; i++) {
            SECKILL_ORDER_EXECUTOR.submit(new VoucherOrderHandler(CONSUMER_NAME + "-" + i));
        }
        log.info("异步下单线程已启动，消费者数={}", CONSUMER_THREADS);
    }

    /** 消费线程 */
    private class VoucherOrderHandler implements Runnable {

        private final String consumerName;

        VoucherOrderHandler(String consumerName) {
            this.consumerName = consumerName;
        }

        @Override
        public void run() {
            while (true) {
                try {
                    // 1.读一条新消息，最多阻塞 200ms（避免死循环空转）
                    List<MapRecord<String, Object, Object>> list = stringRedisTemplate.opsForStream().read(
                            Consumer.from(GROUP_NAME, consumerName),
                            StreamReadOptions.empty().count(1).block(BLOCK_TIMEOUT),
                            StreamOffset.create(QUEUE_NAME, ReadOffset.lastConsumed())
                    );
                    // 2.没消息，继续下一轮
                    if (list == null || list.isEmpty()) {
                        continue;
                    }
                    // 3.解析消息 → 订单对象
                    MapRecord<String, Object, Object> record = list.get(0);
                    Map<Object, Object> value = record.getValue();
                    VoucherOrder voucherOrder = BeanUtil.fillBeanWithMap(value, new VoucherOrder(), true);
                    // 4.处理订单
                    handleVoucherOrder(voucherOrder);
                    // 5.ACK 确认，消息从 pending 移除
                    stringRedisTemplate.opsForStream().acknowledge(QUEUE_NAME, GROUP_NAME, record.getId());
                } catch (Exception e) {
                    log.error("处理订单异常", e);
                    // 6.出异常了，去 pending list 里捞回来重试
                    handlePendingList();
                }
            }
        }

        /** 处理 pending list（已投递但未 ACK 的消息） */
        private void handlePendingList() {
            while (true) {
                try {
                    List<MapRecord<String, Object, Object>> list = stringRedisTemplate.opsForStream().read(
                            Consumer.from(GROUP_NAME, consumerName),
                            StreamReadOptions.empty().count(1),
                            StreamOffset.create(QUEUE_NAME, ReadOffset.from("0"))
                    );
                    if (list == null || list.isEmpty()) {
                        // pending 清空了，回到正常循环
                        break;
                    }
                    MapRecord<String, Object, Object> record = list.get(0);
                    VoucherOrder voucherOrder = BeanUtil.fillBeanWithMap(record.getValue(), new VoucherOrder(), true);
                    handleVoucherOrder(voucherOrder);
                    stringRedisTemplate.opsForStream().acknowledge(QUEUE_NAME, GROUP_NAME, record.getId());
                } catch (Exception e) {
                    log.error("处理 pending 订单异常", e);
                }
            }
        }
    }

    private void handleVoucherOrder(VoucherOrder voucherOrder) {
        Long userId = voucherOrder.getUserId();
        RLock lock = redissonClient.getLock("lock:order:" + userId);
        boolean isLock = lock.tryLock();
        if (!isLock) {
            log.error("不允许重复下单！userId={}", userId);
            return;
        }
        try {
            createVoucherOrder(voucherOrder);
        } finally {
            lock.unlock();
        }
    }

    private void createVoucherOrder(VoucherOrder voucherOrder) {
        Long userId = voucherOrder.getUserId();
        Long voucherId = voucherOrder.getVoucherId();

        long count = query()
                .eq("user_id", userId)
                .eq("voucher_id", voucherId)
                .count();
        if (count > 0) {
            log.error("用户已经购买过一次！userId={}", userId);
            return;
        }

        boolean success = seckillVoucherService.update()
                .setSql("stock = stock - 1")
                .eq("voucher_id", voucherId)
                .gt("stock", 0)
                .update();
        if (!success) {
            log.error("库存不足！voucherId={}", voucherId);
            return;
        }

        save(voucherOrder);
        log.info("异步创建订单成功，orderId={}，userId={}", voucherOrder.getId(), userId);
    }

    @Override
    public Result seckillVoucher(Long voucherId) {
        Long userId = UserHolder.getUser().getId();
        long orderId = redisIdWorker.nextId("order");

        // 1.执行 Lua：扣库存 + 记用户 + 发消息，三件事原子完成
        Long result = stringRedisTemplate.execute(
                SECKILL_SCRIPT,
                Collections.emptyList(),
                voucherId.toString(),
                userId.toString(),
                String.valueOf(orderId)
        );
        int r = result.intValue();

        // 2.没资格直接返回
        if (r != 0) {
            return Result.fail(r == 1 ? "库存不足" : "不能重复下单");
        }

        // 3.有资格：消息已经进 Redis 了，直接返回订单号
        return Result.ok(orderId);
    }
}
