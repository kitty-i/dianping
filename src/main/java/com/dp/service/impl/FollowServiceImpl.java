package com.dp.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.dp.dto.Result;
import com.dp.entity.Follow;
import com.dp.mapper.FollowMapper;
import com.dp.service.IFollowService;
import com.dp.utils.UserHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import cn.hutool.core.bean.BeanUtil;
import com.dp.dto.UserDTO;
import com.dp.service.IUserService;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import javax.annotation.Resource;

@Service
public class FollowServiceImpl extends ServiceImpl<FollowMapper, Follow> implements IFollowService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public Result follow(Long followUserId, Boolean isFollow) {
        // 1.当前登录用户（粉丝）
        Long userId = UserHolder.getUser().getId();
        String key = "follows:" + userId;

        if (isFollow) {
            // 2.关注：往表里插一行
            Follow follow = new Follow();
            follow.setUserId(userId);
            follow.setFollowUserId(followUserId);
            boolean isSuccess = save(follow);
            if (isSuccess) {
                // 3.表写成功，再把被关注者 id 塞进 Set，供 9.2 求交集
                stringRedisTemplate.opsForSet().add(key, followUserId.toString());
            }
        } else {
            // 4.取关：按 user_id + follow_user_id 删
            boolean isSuccess = remove(new QueryWrapper<Follow>()
                    .eq("user_id", userId)
                    .eq("follow_user_id", followUserId));
            if (isSuccess) {
                // 5.表删成功，Set 里也移掉
                stringRedisTemplate.opsForSet().remove(key, followUserId.toString());
            }
        }
        return Result.ok();
    }

    @Override
    public Result isFollow(Long followUserId) {
        // 1.当前登录用户
        Long userId = UserHolder.getUser().getId();
        // 2.select count(*) from tb_follow where user_id = ? and follow_user_id = ?
        int count = query().eq("user_id", userId).eq("follow_user_id", followUserId).count();
        // 3.大于 0 就是关注了
        return Result.ok(count > 0);
    }

    @Resource
    private IUserService userService;

    @Override
    public Result followCommons(Long id) {
        // 1.当前用户
        Long userId = UserHolder.getUser().getId();
        String key = "follows:" + userId;
        // 2.对方的 key
        String key2 = "follows:" + id;
        // 3.求两个 Set 的交集
        Set<String> intersect = stringRedisTemplate.opsForSet().intersect(key, key2);
        if (intersect == null || intersect.isEmpty()) {
            // 没有共同关注，返回空列表（不要返回 null，前端 v-for 会报错）
            return Result.ok(Collections.emptyList());
        }
        // 4.Set<String> 转 List<Long>
        List<Long> ids = intersect.stream().map(Long::valueOf).collect(Collectors.toList());
        // 5.批量查用户，转 DTO 返回
        List<UserDTO> users = userService.listByIds(ids)
                .stream()
                .map(user -> BeanUtil.copyProperties(user, UserDTO.class))
                .collect(Collectors.toList());
        return Result.ok(users);
    }

}
