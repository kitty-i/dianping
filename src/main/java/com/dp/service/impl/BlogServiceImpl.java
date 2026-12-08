package com.dp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.dp.dto.Result;
import com.dp.dto.UserDTO;
import com.dp.entity.Blog;
import com.dp.entity.User;
import com.dp.mapper.BlogMapper;
import com.dp.service.IBlogService;
import com.dp.service.IUserService;
import com.dp.utils.RedisConstants;
import com.dp.utils.UserHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import com.dp.entity.Follow;
import com.dp.service.IFollowService;
import java.util.List;
import cn.hutool.core.util.StrUtil;
import com.dp.dto.ScrollResult;
import org.springframework.data.redis.core.ZSetOperations;
import java.util.ArrayList;


import javax.annotation.Resource;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {

    @Resource
    private IUserService userService;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Override
    public Result queryBlogById(Long id) {
        // 1.查笔记
        Blog blog = getById(id);
        if (blog == null) {
            return Result.fail("笔记不存在！");
        }
        // 2.补上作者信息
        queryBlogUser(blog);
        // 3.补上"当前登录用户是否点过赞"
        isBlogLiked(blog);
        return Result.ok(blog);
    }

    /** 把作者昵称和头像填进 blog 的 name / icon 字段 */
    private void queryBlogUser(Blog blog) {
        Long userId = blog.getUserId();
        User user = userService.getById(userId);
        blog.setName(user.getNickName());
        blog.setIcon(user.getIcon());
    }

    /** 判断当前登录用户有没有给这篇笔记点过赞，结果写进 blog.isLike */
    private void isBlogLiked(Blog blog) {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            // 没登录就不用判断，isLike 保持 null
            return;
        }
        Long userId = user.getId();
        String key = RedisConstants.BLOG_LIKED_KEY + blog.getId();
        // score 不为 null 说明在 ZSet 里 → 点过赞
        Double score = stringRedisTemplate.opsForZSet().score(key, userId.toString());
        blog.setIsLike(score != null);
    }

    @Override
    public Result likeBlog(Long id) {
        // 1.拿到当前登录用户
        Long userId = UserHolder.getUser().getId();
        // 2.Redis 里查：这个用户点过没
        String key = RedisConstants.BLOG_LIKED_KEY + id;
        Double score = stringRedisTemplate.opsForZSet().score(key, userId.toString());

        if (score == null) {
            // 3.没点过 → 数据库点赞数 +1
            boolean isSuccess = update().setSql("liked = liked + 1").eq("id", id).update();
            if (isSuccess) {
                // 4.数据库改成功，再把 userId 塞进 ZSet，score 用当前毫秒时间戳
                stringRedisTemplate.opsForZSet().add(key, userId.toString(), System.currentTimeMillis());
            }
        } else {
            // 5.点过了 → 再点就是取消：数据库 -1，ZSet 里删掉
            boolean isSuccess = update().setSql("liked = liked - 1").eq("id", id).update();
            if (isSuccess) {
                stringRedisTemplate.opsForZSet().remove(key, userId.toString());
            }
        }
        return Result.ok();
    }

    @Override
    public Result queryBlogLikes(Long id) {
        String key = RedisConstants.BLOG_LIKED_KEY + id;
        // 1.取 ZSet 里按 score（时间戳）升序的前 5 个 userId → 最早点赞的 5 个人
        Set<String> top5 = stringRedisTemplate.opsForZSet().range(key, 0, 4);
        if (top5 == null || top5.isEmpty()) {
            return Result.ok(Collections.emptyList());
        }
        // 2.转成 Long 列表
        List<Long> ids = top5.stream().map(Long::valueOf).collect(Collectors.toList());
        // 3.拼出 "1,2,3" 这种字符串，给下面的 ORDER BY FIELD 用
        String idStr = ids.stream().map(String::valueOf).collect(Collectors.joining(","));
        // 4.按 id 批量查用户，还要按刚才的顺序返回（MySQL 默认会用 id 升序，顺序就乱了）
        List<UserDTO> users = userService.query()
                .in("id", ids)
                .last("ORDER BY FIELD(id," + idStr + ")")
                .list()
                .stream()
                .map(user -> BeanUtil.copyProperties(user, UserDTO.class))
                .collect(Collectors.toList());
        return Result.ok(users);
    }

    @Resource
    private IFollowService followService;
    @Override
    public Result saveBlog(Blog blog) {
        // 1.当前登录用户就是作者
        UserDTO user = UserHolder.getUser();
        blog.setUserId(user.getId());

        // 2.保存笔记（数据库自增 id 会回填到 blog 对象里）
        boolean isSuccess = save(blog);
        if (!isSuccess) {
            return Result.fail("新增笔记失败！");
        }

        // 3.查作者的所有粉丝：select * from tb_follow where follow_user_id = 作者id
        List<Follow> follows = followService.query()
                .eq("follow_user_id", user.getId())
                .list();

        // 4.把笔记 id 推给每个粉丝的收件箱
        for (Follow follow : follows) {
            Long fanId = follow.getUserId();          // 注意：这里要的是 user_id（粉丝），不是 follow_user_id
            String key = RedisConstants.FEED_KEY + fanId;
            stringRedisTemplate.opsForZSet().add(
                    key,
                    blog.getId().toString(),
                    System.currentTimeMillis()
            );
        }

        // 5.返回笔记 id
        return Result.ok(blog.getId());
    }
    @Override
    public Result queryBlogOfFollow(Long max, Integer offset) {
        // 1.当前用户
        Long userId = UserHolder.getUser().getId();
        String key = RedisConstants.FEED_KEY + userId;

        // 2.从收件箱里倒序取：score 在 [0, max] 之间，跳过 offset 个，取 2 条
        Set<ZSetOperations.TypedTuple<String>> typedTuples = stringRedisTemplate.opsForZSet()
                .reverseRangeByScoreWithScores(key, 0, max, offset, 2);
        if (typedTuples == null || typedTuples.isEmpty()) {
            return Result.ok();
        }

        // 3.解析出 blogId 列表，同时算出下一次的 minTime 和 offset
        List<Long> ids = new ArrayList<>(typedTuples.size());
        long minTime = 0;   // 本次查询里最小的 score
        int os = 1;         // 最小 score 出现了几次
        for (ZSetOperations.TypedTuple<String> tuple : typedTuples) {
            ids.add(Long.valueOf(tuple.getValue()));
            long time = tuple.getScore().longValue();
            if (time == minTime) {
                os++;          // 同一个时间戳，计数 +1
            } else {
                minTime = time; // 换了一个更小的时间戳，重新计数
                os = 1;
            }
        }
        // 4.关键一步：如果本次最小 score 和上次的 max 一样，说明是同分续取，offset 不用再加
        os = minTime == max ? os : os + offset;

        // 5.按 id 查笔记，顺序要和 Redis 里一致
        String idStr = StrUtil.join(",", ids);
        List<Blog> blogs = query()
                .in("id", ids)
                .last("ORDER BY FIELD(id," + idStr + ")")
                .list();

        // 6.补作者信息 + 是否点赞
        for (Blog blog : blogs) {
            queryBlogUser(blog);
            isBlogLiked(blog);
        }

        // 7.打包返回
        ScrollResult r = new ScrollResult();
        r.setList(blogs);
        r.setMinTime(minTime);
        r.setOffset(os);
        return Result.ok(r);
    }



}
