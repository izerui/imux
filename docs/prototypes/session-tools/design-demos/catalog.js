const services = [
  ['imux_mobile','手机传送','smartphone',`send_file 发送文件|把本机文件发到当前绑定的手机聊天，支持音频。
send_image 发送图片|把本机图片发到手机，平台不支持时改发文件。
send_video 发送视频|把视频发到手机，支持附带封面和时长。
get_mobile_status 查看手机连接|查看绑定的聊天、连接状态和媒体大小限制。`],
  ['imux_session','会话控制','messages-square',`review_once 审查一次|本轮结束后请搭档审查改动，不开启持续结对。
enable_pair_programming 开启结对|每轮结束后由搭档审查并反馈，可指定搭档。
disable_pair_programming 关闭结对|停止持续审查，同时取消正在进行或已预约的审查。
get_pair_status 查看结对状态|查看当前搭档、审查进度和单次预约。
report_progress 上报进度|在会话顶部显示当前动作与预计完成百分比。
continuous_dictation 连续听写|查看或切换发送后继续听写的偏好，不直接开启麦克风。
enable_read_aloud 开启朗读|通过电脑扬声器朗读本会话的新回复。
disable_read_aloud 停止朗读|立即停止当前朗读，并关闭后续自动朗读。
get_read_aloud_status 查看朗读状态|查看是否开启、是否正在朗读和最近的失败原因。`],
  ['imux_code','代码导航','workflow',`find_references 查找用法|查找引用位置和相关测试。
call_hierarchy 追踪调用链|向上查谁调用了它，向下查它又调用了谁。
type_hierarchy 查看继承关系|查找父类、接口、实现和被重写的方法。
file_outline 浏览文件结构|按层级列出文件里的声明、签名和所在行号。`],
  ['idea','IDE 工具','panels-top-left',`build_project 构建项目|编译项目或指定文件，返回错误和警告。
get_file_problems 检查单个文件|列出文件中的问题、严重程度和位置。
lint_files 批量检查文件|对多个文件执行代码检查，可按严重程度筛选。
execute_run_configuration 运行配置|启动已有配置或指定行上的可运行入口。
get_run_configurations 查看运行配置|列出工程的运行配置或文件中的可运行入口。
analyze_calls 分析调用|查看某个方法的调用方或被调用方。
get_project_dependencies 查看依赖|列出项目库及其版本与来源。
get_project_modules 查看模块|列出工程模块及其类型。
create_new_file 新建文件|在工程内创建文件，可指定初始内容。
get_all_open_file_paths 查看已打开文件|列出编辑器中已打开的文件路径。
list_directory_tree 查看目录树|按指定深度展开目录结构。
open_file_in_editor 打开文件|在 IDE 编辑器里打开指定文件。
reformat_file 格式化文件|应用项目的代码风格。
execute_tool 执行 IDE 工具|按名称和参数调用指定工具。
read_file 读取文件|按行读取项目文件或依赖源码。
apply_patch 应用补丁|批量添加、删除、移动或更新项目文件。
search_file 搜索文件|按路径匹配模式查找文件。
search_regex 正则搜索|在文件内容里按正则表达式查找。
search_symbol 查找符号|按名称查找类、方法或字段。
search_text 搜索文字|查找指定文本并返回行列位置。
get_symbol_info 查看符号信息|查看指定位置的类型、声明和文档。
rename_refactoring 重命名|修改符号名称，并同步更新相关引用。
xdebug_control_session 控制调试|单步、继续、暂停或停止调试。
xdebug_evaluate_expression 求值|在暂停的栈帧中计算表达式。
xdebug_get_debugger_status 查看调试状态|列出当前调试会话和状态。
xdebug_get_frame_values 查看变量|查看指定栈帧中的变量和参数。
xdebug_get_stack 查看调用栈|列出当前线程的执行路径。
xdebug_get_threads 查看线程|列出暂停会话中的线程。
xdebug_get_value_by_path 读取嵌套值|沿属性路径查看对象内部的值。
xdebug_list_breakpoints 列出断点|查看断点位置、条件和启用状态。
xdebug_remove_breakpoint 移除断点|按位置或标识移除断点。
xdebug_run_to_line 运行到指定行|继续执行直到到达目标行。
xdebug_set_breakpoint 设置断点|创建或更新断点和日志点。
xdebug_set_variable 修改变量|修改暂停栈帧中的变量值。
xdebug_start_debugger_session 启动调试|从运行配置或代码入口启动调试。
execute_terminal_command 运行终端命令|在 IDE 终端中运行命令。
configure_python_interpreter 配置解释器|为文件所属模块配置 Python 环境。
get_python_environment 查看 Python 环境|读取解释器路径、版本和包管理器。
generate_inspection_kts_api 查看检查接口|获取检查脚本可用的类型与方法。
generate_inspection_kts_examples 获取检查示例|查看检查脚本的示例模板。
generate_psi_tree 生成语法树|查看 Java 或 Kotlin 片段的语法结构。
run_inspection_kts 运行检查脚本|编译脚本并检查目标文件。
get_repositories 查看仓库|列出项目中的版本控制根目录。
git_status 查看 Git 状态|查看暂存区和工作区变更。
cancel_sql_query 取消查询|停止正在运行的 SQL 查询。
create_database_connection 新建数据库连接|按数据库类型和地址创建数据源。
edit_database_connection 编辑数据库连接|更新已有数据源的驱动和地址。
execute_sql_query 执行 SQL|在指定数据库中运行查询。
fetch_query_result 读取查询结果|分页读取已执行查询的结果。
get_database_object_description 查看对象结构|查看数据库对象的列、键和索引。
introspect_schema 加载架构|读取或刷新数据库架构的元数据。
list_database_connections 查看数据源|列出工程中配置的数据库连接。
list_database_schemas 查看数据库架构|列出指定连接下的架构。
list_recent_sql_queries 查看近期查询|列出最近执行或正在运行的查询。
list_schema_object_kinds 查看对象类型|列出架构支持的对象种类。
list_schema_objects 查看架构对象|按类型列出架构中的对象。
preview_table_data 预览数据表|查看表或视图中的少量记录。
test_database_connection 测试连接|检查数据源是否可达。`]
].map(([id,label,icon,raw],i)=>({id,label,icon,i,tools:raw.split('\n').map(line=>{
  const [key,desc]=line.split('|'), k=key.indexOf(' ');
  return {name:key.slice(0,k),title:key.slice(k+1),desc,i};
})}));
