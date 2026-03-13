<script setup lang='ts'>
import { computed, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useChat } from '../chat/hooks/useChat'
import { homeStore, useChatStore } from '@/store'
import {
  getInitChat,
  mlog,
  subModel,
  localSaveAny,
  canVisionModel,
  isTTS,
  subTTS,
  file2blob,
  whisperUpload,
  getHistoryMessage,
  checkDisableGpt4,
  chatSetting,
  isCanBase64Model,
} from '@/api'
import { createSession, getSessionById } from '@/api/session'
import { getUserInfo } from '@/api/user'
import { useMessage } from 'naive-ui'
import { t } from '@/locales'

const emit = defineEmits(['finished'])
const { addChat, updateChatSome } = useChat()
const chatStore = useChatStore()
const st = ref({ uuid: '1002', index: -1, chatType: 0, appId: '' })
const controller = ref<AbortController>()
const dataSources = computed(() => chatStore.getChatByUuid(+st.value.uuid))
const ms = useMessage()
const textRz = ref<string[]>([])
const finished = ref<boolean>(false)

const goFinish = () => {
  if (finished.value)
    return
  finished.value = true
  updateChatSome(+st.value.uuid, st.value.index, {
    dateTime: new Date().toLocaleString(),
    loading: false,
  })
  emit('finished')
  homeStore.setMyData({ act: 'scrollToBottomIfAtBottom' })
  mlog('🐞 goFinish2', st.value.uuid)
}

const getMessage = async (start = 1000, loadingCnt = 3) => {
  return getHistoryMessage(dataSources.value, loadingCnt, start)
}

watch(
  () => textRz.value,
  (n) => {
    if (n.length === 0)
      return
    updateChatSome(+st.value.uuid, st.value.index, {
      dateTime: new Date().toLocaleString(),
      text: n.join(''),
    })
    homeStore.setMyData({ act: 'scrollToBottomIfAtBottom' })
  },
  { deep: true },
)

const { uuid } = useRoute().params as { uuid: string }

watch(() => homeStore.myData.act, async (n) => {
  if (n === 'gpt.submit' || n === 'gpt.whisper') {
    finished.value = false

    const dd: any = homeStore.myData.actData

    const uuid2 = dd.uuid ?? uuid
    st.value.uuid = uuid2
    st.value.chatType = dd.chatType
    st.value.appId = dd.appId ?? ''

    const chatSet = new chatSetting(+st.value.uuid)
    const nGptStore = chatSet.getGptConfig()

    mlog('gpt.submit', dd, dd.uuid, nGptStore)

    let model = nGptStore.model

    if (checkDisableGpt4(model)) {
      ms.error(t('mj.disableGpt4'))
      homeStore.setMyData({ act: 'stopLoading' })
      return false
    }

    const promptMsg = getInitChat(dd.prompt)

    if (dd.fileBase64 && dd.fileBase64.length > 0) {
      if (!canVisionModel(model))
        model = 'gpt-image'

      nGptStore.hasAttachment = true
      chatSet.save({ hasAttachment: true })
      mlog('🐞 检测到附件，设置hasAttachment为true')

      try {
        const images = await localSaveAny(JSON.stringify(dd.fileBase64))
        mlog('key', images)
        promptMsg.opt = { images: [images] }
      }
      catch (e) {
        mlog('localSaveAny error', e)
      }
    }
    else {
      nGptStore.hasAttachment = false
      chatSet.save({ hasAttachment: false })
      mlog('🐞 没有附件，设置hasAttachment为false')
    }

    if (n === 'gpt.whisper') {
      nGptStore.hasAttachment = true
      chatSet.save({ hasAttachment: true })
      mlog('🐞 语音识别，设置hasAttachment为true')

      try {
        const bb = await file2blob(dd.file)
        const lkey = await localSaveAny(bb)
        mlog('key', lkey)
        promptMsg.opt = { lkey }
        promptMsg.text = 'Loading...'
        promptMsg.model = 'whisper-1'
        if (dd.duration && dd.duration > 0)
          promptMsg.text = `${t('mj.lang')} ${dd.duration.toFixed(2)}s`
        addChat(+uuid2, promptMsg)
        homeStore.setMyData({ act: 'scrollToBottom' })
      }
      catch (e) {
        mlog('localSaveAny error', e)
        ms.error(t('mj.noSupperChrom'))
        return
      }

      try {
        const formData = new FormData()
        formData.append('file', dd.file)
        formData.append('model', 'whisper-1')
        const whisper = await whisperUpload(formData)
        mlog('whisper 内容>> ', whisper)
        const opt = { duration: 0, ...promptMsg.opt }
        opt.duration = dd.duration ?? 0
        updateChatSome(+uuid2, dataSources.value.length - 1, { text: whisper.text, opt })
        dd.prompt = whisper.text
      }
      catch (e) {
        updateChatSome(+uuid2, dataSources.value.length - 1, {
          text: `${t('mj.fail')}：${e}`,
        })
        homeStore.setMyData({ act: 'stopLoading' })
        return
      }
    }
    else {
      addChat(+uuid2, promptMsg)
      homeStore.setMyData({ act: 'scrollToBottom' })
    }

    const outMsg: Chat.Chat = {
      dateTime: new Date().toLocaleString(),
      text: t('mj.thinking'),
      loading: true,
      inversion: false,
      error: false,
      conversationOptions: null,
      requestOptions: { prompt: dd.prompt, options: {} },
      uuid: +uuid2,
      model,
      myid: `${Date.now()}`,
    }

    if (nGptStore.gpts)
      outMsg.logo = nGptStore.gpts.logo

    addChat(+uuid2, outMsg)
    st.value.index = dataSources.value.length - 1
    if (textRz.value.length >= 0)
      textRz.value = []

    homeStore.setMyData({ act: 'scrollToBottom' })

    // 关键修改：
    // Dify 的上下文由后端 conversation_id 维护
    // 前端这里不要再把 historyMesg 重新拼进 message 里
    const message: any[] = []

    if (dd.fileBase64 && dd.fileBase64.length > 0) {
      if (isCanBase64Model(model)) {
        const obj = {
          role: 'user',
          content: [] as any[],
        }
        obj.content.push({ type: 'text', text: dd.prompt })
        dd.fileBase64.forEach((f: any) => {
          obj.content.push({ type: 'image_url', image_url: { url: f } })
        })
        message.push(obj)
      }
      else {
        let cc = dd.prompt
        const arr = dd.fileBase64.filter((ff: string) => ff.indexOf('http') > -1)
        if (arr.length > 0)
          cc = `${arr.join(' ')} ${cc}`
        message.push({ role: 'user', content: cc })
      }
    }
    else {
      message.push({ role: 'user', content: dd.prompt })
    }

    let opt = {}
    if (n === 'gpt.whisper') {
      opt = {
        file: dd.file,
      }
    }

    submit(model, message, opt)
  }
  else if (n === 'abort') {
    controller.value && controller.value.abort()
  }
  else if (n === 'gpt.resubmit') {
    finished.value = false

    const dd: any = homeStore.myData.actData
    const uuid2 = dd.uuid ?? uuid
    st.value.uuid = uuid2
    st.value.index = +dd.index

    mlog('gpt.resubmit', dd)
    const historyMesg = await getMessage((+dd.index) - 1, 1)
    mlog('gpt.resubmit historyMesg', historyMesg)
    const nobj = dataSources.value[dd.index]
    const model = nobj.model as string

    if (checkDisableGpt4(model)) {
      ms.error(t('mj.disableGpt4'))
      homeStore.setMyData({ act: 'stopLoading' })
      return false
    }

    if (['whisper-1', 'midjourney'].includes(model)) {
      ms.error(t('mj.noSuppertModel'))
      homeStore.setMyData({ act: 'stopLoading' })
      return
    }

    controller.value = new AbortController()

    // 重新生成仍然保留原来的逻辑
    const message = [
      ...historyMesg,
    ]

    try {
      updateChatSome(+st.value.uuid, st.value.index, {
        dateTime: new Date().toLocaleString(),
        text: '',
        error: false,
        loading: true,
      })
    }
    catch {}

    textRz.value = []
    submit(model, message)
  }
  else if (n === 'gpt.ttsv2') {
    finished.value = false
    const actData: any = homeStore.myData.actData
    mlog('gpt.ttsv2', actData)
    st.value.index = actData.index
    st.value.uuid = actData.uuid
    ms.info(t('mj.ttsLoading'))

    const chatSet = new chatSetting(+st.value.uuid)
    const nGptStore = chatSet.getGptConfig()

    subTTS({ model: 'tts-1', input: actData.text, voice: nGptStore.tts_voice }).then((d) => {
      ms.success(t('mj.ttsSuccess'))
      mlog('subTTS', d)
      updateChatSome(+st.value.uuid, st.value.index, {
        dateTime: new Date().toLocaleString(),
        loading: false,
        opt: { duration: d.duration, lkey: d.saveID },
      })
      setTimeout(() => {
        homeStore.setMyData({ act: 'playtts', actData: { saveID: d.saveID } })
      }, 100)
    }).catch((e) => {
      const emsg = JSON.stringify(e.reason ? JSON.parse(e.reason) : e, null, 2)
      if (e.message !== 'canceled' && emsg.indexOf('aborted') === -1)
        textRz.value.push(`\n${t('mjchat.failReason')} \n\`\`\`\n${emsg}\n\`\`\`\n`)
      goFinish()
    })
  }
})

const submit = (model: string, message: any[], opt?: any) => {
  mlog('提交Model', model)
  const chatSet = new chatSetting(+st.value.uuid)
  const nGptStore = chatSet.getGptConfig()

  // 若无本地 session 记录，则首次发消息时创建后端会话
  // 注意：这里不再由前端生成 conversationId，交给后端 DifyServiceImpl 处理
  const uuidNum = +st.value.uuid
  ;(async () => {
    let uid: number | undefined
    try {
      const info = await getUserInfo()
      uid = Number(info?.data?.user?.userId)
    }
    catch {}

    let exists = false
    try {
      const resp: any = await getSessionById(uuidNum)
      const data = resp?.data ?? resp?.rows ?? null
      exists = !!(data && (Array.isArray(data) ? data.length > 0 : true))
      mlog('session exists check', { uuid: uuidNum, exists, raw: resp })
    }
    catch {
      exists = false
    }

    if (!exists) {
      const last = message[message.length - 1]
      let sessionTitle = 'New Chat'
      try {
        if (typeof last?.content === 'string')
          sessionTitle = last.content
        else if (Array.isArray(last?.content)) {
          const textItem = last.content.find((c: any) => c?.type === 'text')
          sessionTitle = textItem?.text || sessionTitle
        }
        sessionTitle = (sessionTitle || 'New Chat').slice(0, 50)
      }
      catch {}

      try {
        await createSession({
          id: uuidNum,
          userId: uid,
          sessionTitle,
        })
        chatSet.save({ sessionSynced: true })
      }
      catch {
        // 忽略错误，继续发送
      }
    }
    else {
      chatSet.save({ sessionSynced: true })
    }
  })()

  chatSet.save({
    hasAttachment: nGptStore.hasAttachment,
    autoSelectModel: nGptStore.autoSelectModel,
  })

  mlog('🐞 submit函数中的参数:', {
    hasAttachment: nGptStore.hasAttachment,
    autoSelectModel: nGptStore.autoSelectModel,
    uuid: st.value.uuid,
  })

  controller.value = new AbortController()

  if (model === 'whisper-1') {
    const formData = new FormData()
    formData.append('file', opt.file)
    formData.append('model', 'whisper-1')

    whisperUpload(formData).then((r) => {
      textRz.value.push(r.text)
      goFinish()
    }).catch((e) => {
      const emsg = (e.message ?? JSON.stringify(e))
      textRz.value.push(`\n${t('mj.failOcr')}:\n\`\`\`\n${emsg}\n\`\`\`\n`)
      goFinish()
    })
    return
  }
  else if (isTTS(model)) {
    const text = message[message.length - 1].content
    mlog('whisper-tts', message[message.length - 1], text)
    subTTS({ model, input: text, voice: nGptStore.tts_voice }).then((d) => {
      mlog('subTTS', d)
      updateChatSome(+st.value.uuid, st.value.index, {
        dateTime: new Date().toLocaleString(),
        loading: false,
        text: 'ok',
        opt: { duration: d.duration, lkey: d.saveID },
      })
      goFinish()
      setTimeout(() => {
        homeStore.setMyData({ act: 'playtts', actData: { saveID: d.saveID } })
      }, 100)
    }).catch((e) => {
      const emsg = JSON.stringify(e.reason ? JSON.parse(e.reason) : e, null, 2)
      if (e.message !== 'canceled' && emsg.indexOf('aborted') === -1)
        textRz.value.push(`\n${t('mjchat.failReason')} \n\`\`\`\n${emsg}\n\`\`\`\n`)
      goFinish()
    })
  }
  else {
    subModel({
      message,
      model,
      uuid: st.value.uuid,
      onMessage: (d) => {
        mlog('🐞消息', d)
        if (finished.value)
          return

        const txt = d?.text ?? ''
        const isModelError = typeof txt === 'string' && (
          txt.includes('未找到模型名称')
          || txt.includes('模型选择和服务获取失败')
          || txt.toLowerCase().includes('model') && txt.toLowerCase().includes('not found')
        )

        if (isModelError) {
          try {
            const cs = new chatSetting(+st.value.uuid)
            cs.save({ conversationId: undefined })
          }
          catch {}
          try {
            updateChatSome(+st.value.uuid, st.value.index, { error: true })
          }
          catch {}
          textRz.value.push(`\n${t('mjchat.failReason')}\n\`\`\`\n${txt}\n\`\`\`\n`)
          goFinish()
          return
        }

        textRz.value.push(txt)
      },
      onError: (e: any) => {
        mlog('onError', e)
        const emsg = JSON.stringify(e.reason ? JSON.parse(e.reason) : e, null, 2)

        try {
          const raw = typeof e?.reason === 'string' ? e.reason : emsg
          const hit = raw && (raw.includes('未找到模型名称') || raw.includes('模型选择和服务获取失败'))
          if (hit) {
            const cs = new chatSetting(+st.value.uuid)
            cs.save({ conversationId: undefined })
          }
        }
        catch {}

        try {
          updateChatSome(+st.value.uuid, st.value.index, { error: true })
        }
        catch {}

        if (e.message !== 'canceled' && emsg.indexOf('aborted') === -1)
          textRz.value.push(`\n${t('mjchat.failReason')}\n\`\`\`\n${emsg}\n\`\`\`\n`)
        goFinish()
      },
      signal: controller.value.signal,
      kid: '',
      chatType: st.value.chatType,
      appId: st.value.appId,
      hasAttachment: nGptStore.hasAttachment,
      autoSelectModel: nGptStore.autoSelectModel,
    }).then(() => goFinish()).catch((e) => {
      if (e.message !== 'canceled')
        textRz.value.push(`\n${t('mj.fail')}:\n\`\`\`\n${e.reason ?? JSON.stringify(e, null, 2)}\n\`\`\`\n`)
      goFinish()
    })
  }
}

homeStore.setMyData({ isLoader: false })
</script>

<template>

</template>