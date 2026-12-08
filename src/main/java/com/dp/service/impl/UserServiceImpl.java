package com.dp.service.impl;

import cn.hutool.core.util.RandomUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.dp.dto.Result;
import com.dp.entity.User;
import com.dp.mapper.UserMapper;
import com.dp.service.IUserService;
import com.dp.utils.RegexUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import com.dp.dto.LoginFormDTO;
import com.dp.utils.SystemConstants;
import cn.hutool.core.bean.BeanUtil;
import com.dp.dto.UserDTO;
import static com.dp.utils.RedisConstants.*;
import cn.hutool.core.bean.copier.CopyOptions;
import cn.hutool.core.lang.UUID;


import org.springframework.data.redis.core.StringRedisTemplate;
import javax.annotation.Resource;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import com.dp.utils.UserHolder;
import com.dp.utils.RedisConstants;


import javax.servlet.http.HttpSession;

/**
 * <p>
 * 服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Slf4j
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {

    @Override
    public Result sendCode(String phone, HttpSession session) {
        // 1.校验手机号
        if (RegexUtils.isPhoneInvalid(phone)) {
            return Result.fail("手机号格式错误！");
        }
        // 2.生成验证码
        String code = RandomUtil.randomNumbers(6);
        // 3.保存到 Redis：key = login:code:手机号，2 分钟过期
        stringRedisTemplate.opsForValue().set(LOGIN_CODE_KEY + phone, code, LOGIN_CODE_TTL, TimeUnit.MINUTES);
        // 4.发送验证码（模拟）
        log.debug("发送短信验证码成功，验证码：{}", code);
        return Result.ok();
    }


    @Override
    public Result login(LoginFormDTO loginForm, HttpSession session) {
        // 1.校验手机号
        String phone = loginForm.getPhone();
        if (RegexUtils.isPhoneInvalid(phone)) {
            return Result.fail("手机号格式错误！");
        }
        // 2.从 Redis 取验证码并校验
        String cacheCode = stringRedisTemplate.opsForValue().get(LOGIN_CODE_KEY + phone);
        String code = loginForm.getCode();
        if (cacheCode == null || !cacheCode.equals(code)) {
            return Result.fail("验证码错误");
        }
        // 3.查用户，没有就注册
        User user = query().eq("phone", phone).one();
        if (user == null) {
            user = createUserWithPhone(phone);
        }
        // 4.生成 token（前端要拿着它来证明身份）
        String token = UUID.randomUUID().toString(true);
        // 5.User 转 UserDTO，再转成 Map（Hash 的 value 只能是 String）
        UserDTO userDTO = BeanUtil.copyProperties(user, UserDTO.class);
        Map<String, Object> userMap = BeanUtil.beanToMap(userDTO, new HashMap<>(),
                CopyOptions.create()
                        .setIgnoreNullValue(true)
                        .setFieldValueEditor((fieldName, fieldValue) -> fieldValue.toString()));
        // 6.存 Hash：login:token:xxx → {id, nickName, icon}
        String tokenKey = LOGIN_USER_KEY + token;
        stringRedisTemplate.opsForHash().putAll(tokenKey, userMap);
        // 7.设置有效期
        stringRedisTemplate.expire(tokenKey, LOGIN_USER_TTL, TimeUnit.MINUTES);
        // 8.返回 token 给前端
        return Result.ok(token);
    }


    private User createUserWithPhone(String phone) {
        // 1.创建用户对象
        User user = new User();
        user.setPhone(phone);
        // 2.昵称：user_ + 10位随机字符串
        user.setNickName(SystemConstants.USER_NICK_NAME_PREFIX + RandomUtil.randomString(10));
        // 3.保存到数据库
        save(user);
        return user;
    }
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public Result sign() {
        // 1. 拿到当前登录用户（Token 拦截器已经放进 ThreadLocal）
        Long userId = UserHolder.getUser().getId();

        // 2. 拿到当前时间
        LocalDateTime now = LocalDateTime.now();

        // 3. 拼 key：sign:1011:202612   —— 一个用户一个月一个 key
        String keySuffix = now.format(DateTimeFormatter.ofPattern(":yyyyMM"));
        String key = RedisConstants.USER_SIGN_KEY + userId + keySuffix;

        // 4. 今天是本月的第几天（1~31）
        int dayOfMonth = now.getDayOfMonth();

        // 5. 把第 dayOfMonth-1 位置 1（offset 从 0 开始）
        stringRedisTemplate.opsForValue().setBit(key, dayOfMonth - 1, true);

        return Result.ok();
    }

    @Override
    public Result signCount() {
        // 1. 拿到当前登录用户
        Long userId = UserHolder.getUser().getId();

        // 2. 拿到当前时间
        LocalDateTime now = LocalDateTime.now();

        // 3. 拼 key
        String keySuffix = now.format(DateTimeFormatter.ofPattern(":yyyyMM"));
        String key = USER_SIGN_KEY + userId + keySuffix;

        // 4. 今天是本月的第几天
        int dayOfMonth = now.getDayOfMonth();

        // 5. 从今天（dayOfMonth-1）开始往前一位一位看，遇到 0 就停
        int count = 0;
        for (int i = dayOfMonth - 1; i >= 0; i--) {
            Boolean bit = stringRedisTemplate.opsForValue().getBit(key, i);
            if (Boolean.TRUE.equals(bit)) {
                count++;      // 这一天签了，+1，继续往前
            } else {
                break;        // 这一天没签，断了，结束
            }
        }
        return Result.ok(count);
    }




}

