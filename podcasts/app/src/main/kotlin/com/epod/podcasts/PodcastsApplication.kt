package com.epod.podcasts

import com.epod.eink.system.EInkApplication

class PodcastsApplication : EInkApplication<AppContainer>() {
    override fun createContainer(): AppContainer = AppContainer(this)
    override fun onPrewarmContainer(container: AppContainer) = container.prewarmAsync()
    override fun onTrimContainerMemory(container: AppContainer, level: Int) = container.trimMemory(level)
}
