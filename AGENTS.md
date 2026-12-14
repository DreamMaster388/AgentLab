1、本项目是Agent实验平台，初步的主要功能是Agent配置的增删，根据配置下发任务队列，/home/lyd/code/MyCode中的worker从任务队列中领取任务，处理完毕后返回由平台进行汇总

2、项目处于开发阶段，涉及到持久化内容的改动，不要为过期的持久化内容作兼容

3、管理端（AgentLab）的人机交互接口统一使用包装对象，写到controller/admin，管理端和worker的交互统一使用裸对象，写到controller/worker