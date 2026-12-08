package com.dp.service;

import com.dp.dto.Result;
import com.dp.entity.Blog;
import com.baomidou.mybatisplus.extension.service.IService;

public interface IBlogService extends IService<Blog> {

    Result queryBlogById(Long id);
    Result likeBlog(Long id);

    Result queryBlogLikes(Long id);
    Result saveBlog(Blog blog);
    Result queryBlogOfFollow(Long max, Integer offset);


}
