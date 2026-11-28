package com.example.tombonotes.di

import com.example.tombonotes.core.crypto.Argon2KtHasher
import com.example.tombonotes.core.crypto.Argon2idHasher
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class CryptoModule {
    @Binds
    abstract fun bindArgon2(impl: Argon2KtHasher): Argon2idHasher
}
