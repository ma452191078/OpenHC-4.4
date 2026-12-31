// 车机 DiServer 的导航接口（INavigationDI）。事务码：1 = turnByTurn。
package com.ecarx.dim_interaction.bussiness.bean;

import com.ecarx.dim_interaction.bussiness.bean.Turn;

interface INavigationDI {
    void turnByTurn(in Turn turn);
}
