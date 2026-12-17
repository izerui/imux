"""imux 包装 freehand 函数的唯一写法：出了问题就照 freehand 原样走。

注入脚本（sitecustomize.py）与续问器（imux_keepalive.py）改 freehand 的每一处都经过 [around]，它保证：

1. 装的时候：原函数取不到签名、或要用的参数名它已经没有了，当场抛出——这一项记为没生效，原函数一处不动。
2. 用的时候：参数原封不动交给原函数（imux 要改参数的，改不成就用原参数）；原函数自己出错照常抛出，与没装 imux 时一样。
3. imux 加的部分（before / after / always）出任何错都只跳过这一部分：after 失败交回原函数的结果，并调 *failed* 报告。

各处不再自己写「先调原函数、再做 imux 的事」，新加一项也自动带上这条退路。
"""
import functools
import inspect


def around(original, *, needs=(), before=None, after=None, always=None, failed=None):
    """
    返回包好的函数。钩子拿到的 *args* 是按原函数签名对上名字的实参（{参数名: 值}，没传的取默认值），与 *ctx*（这次调用
    共用的字典）：

    - before(args, ctx)：调原函数之前。可以改 args 里已有的参数（改成的值会交给原函数）；出错时用原参数调。
    - after(result, args, ctx)：原函数正常返回后，返回值作为最终结果；出错时交回原函数的结果。
    - always(args, ctx, error)：无论原函数成败都跑（error 是它抛出的异常或 None），用来收尾；出错只报告。
      before 中途失败时也跑，ctx 里只有 before 来得及放进去的东西。
    - failed(where, error)：上面任何一个钩子出错时调用（where 是 "before" / "after" / "always"），它自己出错也不外抛。

    *needs*：钩子要用到的参数名，装的时候就查原函数有没有。
    """
    if not callable(original):
        raise TypeError("not callable: {!r}".format(original))
    signature = inspect.signature(original)
    missing = [name for name in needs if name not in signature.parameters]
    if missing:
        raise TypeError("{} has no parameter {}".format(getattr(original, "__qualname__", original), ", ".join(missing)))

    def report(where, error):
        if failed is not None:
            try:
                failed(where, error)
            except Exception:
                pass

    def finish(named, ctx, error):
        if always:
            try:
                always(named, ctx, error)
            except Exception as failure:
                report("always", failure)

    @functools.wraps(original)
    def wrapper(*args, **kwargs):
        try:
            bound = signature.bind(*args, **kwargs)
            bound.apply_defaults()
        except Exception as error:
            # 对不上签名：调用方本身就传错了，交给原函数照常报错；imux 这一次什么也不做
            report("before", error)
            return original(*args, **kwargs)
        named, ctx = bound.arguments, {}
        call_args, call_kwargs = args, kwargs
        if before:
            try:
                before(named, ctx)
                call_args, call_kwargs = bound.args, bound.kwargs
            except Exception as error:
                report("before", error)
                call_args, call_kwargs = args, kwargs      # 改了一半的参数不用，照原样调
        try:
            result = original(*call_args, **call_kwargs)
        except BaseException as raised:
            finish(named, ctx, raised)
            raise
        final = result
        if after:
            try:
                final = after(result, named, ctx)
            except Exception as failure:
                report("after", failure)
                final = result
        finish(named, ctx, None)
        return final

    return wrapper
